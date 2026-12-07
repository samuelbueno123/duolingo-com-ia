package com.duolinfo.ia.proj.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.UUID;

import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingResponseWrapper;

import com.duolinfo.ia.proj.dto.security.SecurityDtos.ClientRequestProof;
import com.duolinfo.ia.proj.dto.security.SecurityDtos.ServerProof;
import com.duolinfo.ia.proj.service.AsymmetricCryptoService;
import com.duolinfo.ia.proj.service.ClientSecurityRegistryService;
import com.duolinfo.ia.proj.service.ClientSecurityRegistryService.RegisteredClient;
import com.duolinfo.ia.proj.service.JwtService;
import com.duolinfo.ia.proj.service.JwtService.PublicApiTokenClaims;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import tools.jackson.databind.ObjectMapper;

/**
 * Filtro de autenticação criptográfica e integridade para APIs públicas e troca segura entre servidor e front:
 * <ul>
 *   <li>APIs públicas sem token JWT de usuário exigem token JWT curto (máx. 5 min) emitido pelo servidor</li>
 *   <li>O token trafega criptografado com chave pública/privada RSA-OAEP-256 + AES-256-GCM</li>
 *   <li>O corpo da requisição (_clientProof) ou header X-Client-Proof traz o SHA-256 assinado com a chave privada do cliente</li>
 *   <li>Toda resposta /api/** recebe cabeçalhos assinados com a chave privada do servidor (e vice-versa)</li>
 * </ul>
 */
public class PublicApiSecurityFilter extends OncePerRequestFilter {

    public static final String HEADER_CLIENT_PROOF = "X-Client-Proof";
    public static final String HEADER_SERVER_KEY_ID = "X-Server-Key-Id";
    public static final String HEADER_SERVER_TIMESTAMP = "X-Server-Timestamp";
    public static final String HEADER_SERVER_NONCE = "X-Server-Nonce";
    public static final String HEADER_SERVER_BODY_SHA256 = "X-Server-Body-Sha256";
    public static final String HEADER_SERVER_SHA256 = "X-Server-Sha256";
    public static final String HEADER_SERVER_SIGNATURE = "X-Server-Signature";
    public static final String HEADER_SERVER_PROOF = "X-Server-Proof";
    public static final String HEADER_CLIENT_TOKEN_REQUIRED = "X-Client-Token-Required";
    public static final String HEADER_REHANDSHAKE_REQUIRED = "X-Security-Rehandshake-Required";

    private final AsymmetricCryptoService cryptoService;
    private final ClientSecurityRegistryService registryService;
    private final JwtService jwtService;
    private final ObjectMapper objectMapper;
    private final boolean publicApiAuthRequired;
    private final long clockSkewSeconds;

    public PublicApiSecurityFilter(
            AsymmetricCryptoService cryptoService,
            ClientSecurityRegistryService registryService,
            JwtService jwtService,
            ObjectMapper objectMapper,
            boolean publicApiAuthRequired,
            long clockSkewSeconds) {
        this.cryptoService = cryptoService;
        this.registryService = registryService;
        this.jwtService = jwtService;
        this.objectMapper = objectMapper;
        this.publicApiAuthRequired = publicApiAuthRequired;
        this.clockSkewSeconds = Math.max(30L, clockSkewSeconds);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return "OPTIONS".equalsIgnoreCase(request.getMethod());
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {

        String uri = request.getRequestURI();
        String method = request.getMethod() == null ? "GET" : request.getMethod().toUpperCase();

        if (uri != null && uri.startsWith("/api/realtime/")) {
            filterChain.doFilter(request, response);
            return;
        }

        CachedBodySecurityRequestWrapper wrapper;
        if (request instanceof CachedBodySecurityRequestWrapper existing) {
            wrapper = existing;
        } else {
            try {
                wrapper = new CachedBodySecurityRequestWrapper(request, objectMapper, cryptoService::sha256Hex);
            } catch (CachedBodySecurityRequestWrapper.PayloadTooLargeException ex) {
                writeUnauthorized(request, response, HttpStatus.PAYLOAD_TOO_LARGE, "Payload Too Large", ex.getMessage(), false);
                return;
            }
        }

        if (wrapper.isMalformedJson()) {
            writeUnauthorized(
                request,
                response,
                HttpStatus.BAD_REQUEST,
                "Bad Request",
                "JSON ou comprovante de segurança (_clientProof) malformado.",
                false
            );
            return;
        }

        ClientRequestProof proof = wrapper.getBodyClientProof();
        if (proof == null) {
            proof = extractProofFromHeader(wrapper.getHeader(HEADER_CLIENT_PROOF));
            if (proof == null && wrapper.getHeader(HEADER_CLIENT_PROOF) != null) {
                writeUnauthorized(
                    request,
                    response,
                    HttpStatus.UNAUTHORIZED,
                    "Unauthorized",
                    "Cabeçalho X-Client-Proof inválido.",
                    true
                );
                return;
            }
        }

        boolean userAuthenticated = isUserAuthenticated();
        boolean needsPublicApiAuth = publicApiAuthRequired && requiresPublicApiToken(method, uri, userAuthenticated);

        String clientNonce = "";
        if (proof != null) {
            ValidationOutcome outcome = validateClientProof(
                proof,
                method,
                wrapper.getCanonicalTarget(),
                wrapper.getCleanBodySha256()
            );
            if (!outcome.valid()) {
                writeUnauthorized(
                    request,
                    response,
                    HttpStatus.UNAUTHORIZED,
                    "Unauthorized",
                    outcome.message(),
                    outcome.rehandshake()
                );
                return;
            }
            clientNonce = proof.nonce();
        } else if (needsPublicApiAuth) {
            response.setHeader(HEADER_CLIENT_TOKEN_REQUIRED, "true");
            writeUnauthorized(
                request,
                response,
                HttpStatus.UNAUTHORIZED,
                "Unauthorized",
                "Esta API pública exige autenticação temporária (JWT de até 5 min) e comprovante criptográfico.",
                true
            );
            return;
        }

        boolean signApiResponse = uri != null && uri.startsWith("/api/");
        if (!signApiResponse) {
            filterChain.doFilter(wrapper, response);
            return;
        }

        ContentCachingResponseWrapper responseWrapper = response instanceof ContentCachingResponseWrapper existingResp
            ? existingResp
            : new ContentCachingResponseWrapper(response);

        try {
            filterChain.doFilter(wrapper, responseWrapper);
        } finally {
            attachServerProofHeaders(
                responseWrapper,
                method,
                wrapper.getCanonicalTarget(),
                clientNonce,
                responseWrapper.getContentAsByteArray()
            );
            responseWrapper.copyBodyToResponse();
        }
    }

    private ValidationOutcome validateClientProof(
            ClientRequestProof proof,
            String method,
            String canonicalTarget,
            String cleanBodySha256) {
        if (proof.keyId() == null || proof.keyId().isBlank()
                || proof.nonce() == null || proof.nonce().isBlank()
                || proof.timestamp() == null
                || proof.encryptedToken() == null
                || proof.bodySha256() == null || proof.bodySha256().isBlank()
                || proof.sha256() == null || proof.sha256().isBlank()
                || proof.signature() == null || proof.signature().isBlank()) {
            return ValidationOutcome.fail("Comprovante criptográfico incompleto.", true);
        }

        long nowMs = Instant.now().toEpochMilli();
        if (Math.abs(nowMs - proof.timestamp()) > clockSkewSeconds * 1000L) {
            return ValidationOutcome.fail("Timestamp do comprovante expirado.", true);
        }

        RegisteredClient registeredClient = registryService.findClient(proof.keyId()).orElse(null);
        if (registeredClient == null) {
            return ValidationOutcome.fail("Chave pública do cliente desconhecida ou expirada. Execute novo handshake.", true);
        }

        if (!registryService.consumeNonce("req:" + proof.keyId(), proof.nonce())) {
            return ValidationOutcome.fail("Nonce de requisição já utilizado (replay bloqueado).", false);
        }

        String decryptedPublicJwt;
        try {
            decryptedPublicJwt = cryptoService.decryptWithServerPrivateKey(proof.encryptedToken());
        } catch (IllegalArgumentException ex) {
            return ValidationOutcome.fail("Não foi possível descriptografar o token JWT com a chave privada do servidor.", true);
        }

        PublicApiTokenClaims tokenClaims = jwtService.parseAndValidatePublicApiToken(decryptedPublicJwt).orElse(null);
        if (tokenClaims == null || !cryptoService.constantTimeEquals(proof.keyId(), tokenClaims.clientKeyId())) {
            return ValidationOutcome.fail("Token JWT de API pública inválido, expirado ou acima de 5 minutos.", true);
        }

        if (!cryptoService.constantTimeEquals(cleanBodySha256, proof.bodySha256())) {
            return ValidationOutcome.fail("SHA-256 do corpo da requisição não confere com o comprovante enviado.", false);
        }

        String tokenSha256 = cryptoService.sha256Hex(decryptedPublicJwt);
        String canonical = "REQ|" + method
            + "|" + canonicalTarget
            + "|" + proof.timestamp()
            + "|" + proof.nonce()
            + "|" + proof.keyId()
            + "|" + tokenSha256
            + "|" + cleanBodySha256;

        String expectedSha = cryptoService.sha256Hex(canonical);
        if (!cryptoService.constantTimeEquals(expectedSha, proof.sha256())) {
            return ValidationOutcome.fail("SHA-256 do comprovante de requisição inválido.", false);
        }

        if (!cryptoService.verifySha256Signature(canonical, proof.signature(), registeredClient.signingPublicKey())) {
            return ValidationOutcome.fail("Assinatura do comprovante inválida para a chave pública do cliente.", true);
        }

        return ValidationOutcome.ok();
    }

    private void attachServerProofHeaders(
            HttpServletResponse response,
            String method,
            String canonicalTarget,
            String clientNonce,
            byte[] responseBodyBytes) {
        long serverTs = Instant.now().toEpochMilli();
        String serverNonce = UUID.randomUUID().toString();
        String bodySha256 = cryptoService.sha256Hex(responseBodyBytes);
        String canonical = "RESP|" + response.getStatus()
            + "|" + method
            + "|" + canonicalTarget
            + "|" + serverTs
            + "|" + serverNonce
            + "|" + (clientNonce == null ? "" : clientNonce)
            + "|" + bodySha256;
        String respSha256 = cryptoService.sha256Hex(canonical);
        String respSignature = cryptoService.signSha256WithServerPrivateKey(canonical);

        response.setHeader(HEADER_SERVER_KEY_ID, cryptoService.getServerKeyId());
        response.setHeader(HEADER_SERVER_TIMESTAMP, String.valueOf(serverTs));
        response.setHeader(HEADER_SERVER_NONCE, serverNonce);
        response.setHeader(HEADER_SERVER_BODY_SHA256, bodySha256);
        response.setHeader(HEADER_SERVER_SHA256, respSha256);
        response.setHeader(HEADER_SERVER_SIGNATURE, respSignature);

        ServerProof proof = new ServerProof(
            cryptoService.getServerKeyId(),
            serverTs,
            serverNonce,
            clientNonce == null ? "" : clientNonce,
            bodySha256,
            "",
            respSha256,
            respSignature
        );
        try {
            String proofJson = objectMapper.writeValueAsString(proof);
            String encoded = Base64.getEncoder().encodeToString(proofJson.getBytes(StandardCharsets.UTF_8));
            response.setHeader(HEADER_SERVER_PROOF, encoded);
        } catch (Exception ignored) {
        }
    }

    private ClientRequestProof extractProofFromHeader(String headerValue) {
        if (headerValue == null || headerValue.isBlank()) {
            return null;
        }
        try {
            String trimmed = headerValue.trim();
            byte[] jsonBytes = trimmed.startsWith("{")
                ? trimmed.getBytes(StandardCharsets.UTF_8)
                : Base64.getDecoder().decode(trimmed);
            return objectMapper.readValue(jsonBytes, ClientRequestProof.class);
        } catch (Exception ex) {
            return null;
        }
    }

    private static boolean isUserAuthenticated() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null
            && auth.isAuthenticated()
            && !(auth instanceof AnonymousAuthenticationToken);
    }

    private static boolean requiresPublicApiToken(String method, String uri, boolean userAuthenticated) {
        if (uri == null || !uri.startsWith("/api/")) {
            return false;
        }
        if (uri.startsWith("/api/security/")) {
            return false;
        }
        if ("POST".equals(method)) {
            if ("/api/auth/login".equals(uri)
                    || "/api/auth/google".equals(uri)
                    || "/api/auth/refresh".equals(uri)
                    || "/api/auth/forgot-password".equals(uri)
                    || "/api/auth/reset-password".equals(uri)
                    || "/api/users".equals(uri)
                    || "/api/institutions/requests".equals(uri)) {
                return true;
            }
            if (!userAuthenticated && ("/api/students".equals(uri) || "/api/teachers".equals(uri))) {
                return true;
            }
        }
        if ("GET".equals(method) && !userAuthenticated) {
            return uri.startsWith("/api/catalog/")
                || "/api/institutions".equals(uri)
                || uri.startsWith("/api/institutions/");
        }
        return false;
    }

    private void writeUnauthorized(
            HttpServletRequest request,
            HttpServletResponse response,
            HttpStatus status,
            String error,
            String message,
            boolean rehandshakeRequired) throws IOException {
        if (rehandshakeRequired) {
            response.setHeader(HEADER_REHANDSHAKE_REQUIRED, "true");
        }
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");

        String correlationId = response.getHeader(CorrelationIdFilter.CORRELATION_ID_HEADER);
        if (correlationId == null || correlationId.isBlank()) {
            correlationId = MDC.get(CorrelationIdFilter.MDC_KEY);
        }
        if (correlationId == null || correlationId.isBlank()) {
            correlationId = "N/A";
        }
        String escapedMessage = (message == null ? "" : message).replace("\\", "\\\\").replace("\"", "\\\"");
        String json = String.format(
            "{\"timestamp\":\"%s\",\"status\":%d,\"error\":\"%s\",\"message\":\"%s\",\"path\":\"%s\",\"correlationId\":\"%s\",\"success\":false}",
            LocalDateTime.now(),
            status.value(),
            error,
            escapedMessage,
            request.getRequestURI(),
            correlationId
        );
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        attachServerProofHeaders(
            response,
            request.getMethod() == null ? "GET" : request.getMethod().toUpperCase(),
            CachedBodySecurityRequestWrapper.buildCanonicalTarget(request),
            "",
            bytes
        );
        response.getWriter().write(json);
    }

    private record ValidationOutcome(boolean valid, String message, boolean rehandshake) {
        static ValidationOutcome ok() {
            return new ValidationOutcome(true, null, false);
        }

        static ValidationOutcome fail(String message, boolean rehandshake) {
            return new ValidationOutcome(false, message, rehandshake);
        }
    }
}
