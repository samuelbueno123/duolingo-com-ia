package com.duolinfo.ia.proj.config;

import java.io.IOException;
import java.time.LocalDateTime;

import org.slf4j.MDC;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;

import com.duolinfo.ia.proj.dto.security.SecurityDtos.ClientRequestProof;
import com.duolinfo.ia.proj.service.AsymmetricCryptoService;
import com.duolinfo.ia.proj.service.RateLimitService;
import com.duolinfo.ia.proj.service.RateLimitService.RateLimitDecision;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import tools.jackson.databind.ObjectMapper;

/**
 * Filtro anti-DDoS executado após CORS e antes da autenticação de usuários:
 * <ul>
 *   <li>Impede flood global por IP (janela curta e janela de 60s)</li>
 *   <li>Restringe criação de contas a 1 requisição a cada 10s por IP</li>
 *   <li>Impõe limite temporal para requisições repetidas idênticas</li>
 * </ul>
 */
public class AntiDdosRateLimitFilter extends OncePerRequestFilter {

    private final RateLimitService rateLimitService;
    private final ClientIpResolver clientIpResolver;
    private final AsymmetricCryptoService cryptoService;
    private final ObjectMapper objectMapper;

    public AntiDdosRateLimitFilter(
            RateLimitService rateLimitService,
            ClientIpResolver clientIpResolver,
            AsymmetricCryptoService cryptoService,
            ObjectMapper objectMapper) {
        this.rateLimitService = rateLimitService;
        this.clientIpResolver = clientIpResolver;
        this.cryptoService = cryptoService;
        this.objectMapper = objectMapper;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String method = request.getMethod();
        String uri = request.getRequestURI();
        if ("OPTIONS".equalsIgnoreCase(method)) {
            return true;
        }
        if (uri == null) {
            return true;
        }
        return uri.startsWith("/actuator/health") || "/actuator/info".equals(uri);
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {

        HttpServletRequest effectiveRequest = request;
        String canonicalTarget;
        String bodySha256;
        String actorKey = null;

        String uri = request.getRequestURI();
        boolean isSse = uri != null && uri.startsWith("/api/realtime/");

        if (!isSse && !(request instanceof CachedBodySecurityRequestWrapper)) {
            try {
                CachedBodySecurityRequestWrapper wrapper = new CachedBodySecurityRequestWrapper(
                    request,
                    objectMapper,
                    cryptoService::sha256Hex
                );
                effectiveRequest = wrapper;
                canonicalTarget = wrapper.getCanonicalTarget();
                bodySha256 = wrapper.getCleanBodySha256();
                ClientRequestProof bodyProof = wrapper.getBodyClientProof();
                if (bodyProof != null && bodyProof.keyId() != null && !bodyProof.keyId().isBlank()) {
                    actorKey = bodyProof.keyId();
                }
            } catch (CachedBodySecurityRequestWrapper.PayloadTooLargeException ex) {
                writeRejectedResponse(
                    request,
                    response,
                    HttpStatus.PAYLOAD_TOO_LARGE,
                    "Payload Too Large",
                    ex.getMessage(),
                    0L
                );
                return;
            }
        } else if (request instanceof CachedBodySecurityRequestWrapper existing) {
            canonicalTarget = existing.getCanonicalTarget();
            bodySha256 = existing.getCleanBodySha256();
            if (existing.getBodyClientProof() != null) {
                actorKey = existing.getBodyClientProof().keyId();
            }
        } else {
            canonicalTarget = CachedBodySecurityRequestWrapper.buildCanonicalTarget(request);
            bodySha256 = "";
        }

        if (actorKey == null || actorKey.isBlank()) {
            String keyIdHeader = request.getHeader("X-Client-Key-Id");
            if (keyIdHeader != null && !keyIdHeader.isBlank()) {
                actorKey = keyIdHeader.trim();
            }
        }

        String clientIp = clientIpResolver.resolve(request);
        if (actorKey == null || actorKey.isBlank()) {
            actorKey = clientIp;
        } else {
            actorKey = clientIp + "|" + actorKey;
        }

        RateLimitDecision decision = rateLimitService.checkRequest(
            clientIp,
            actorKey,
            request.getMethod(),
            canonicalTarget,
            bodySha256
        );

        response.setHeader("X-RateLimit-Limit", String.valueOf(decision.limit()));
        response.setHeader("X-RateLimit-Remaining", String.valueOf(decision.remaining()));

        if (!decision.allowed()) {
            response.setHeader(HttpHeaders.RETRY_AFTER, String.valueOf(decision.retryAfterSeconds()));
            writeRejectedResponse(
                request,
                response,
                HttpStatus.TOO_MANY_REQUESTS,
                "Too Many Requests",
                decision.reason(),
                decision.retryAfterSeconds()
            );
            return;
        }

        filterChain.doFilter(effectiveRequest, response);
    }

    private void writeRejectedResponse(
            HttpServletRequest request,
            HttpServletResponse response,
            HttpStatus status,
            String error,
            String message,
            long retryAfterSeconds) throws IOException {
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");

        String correlationId = resolveCorrelationId(request, response);
        String path = request.getRequestURI();
        String escapedMessage = (message == null ? "" : message).replace("\\", "\\\\").replace("\"", "\\\"");
        String json = String.format(
            "{\"timestamp\":\"%s\",\"status\":%d,\"error\":\"%s\",\"message\":\"%s\",\"path\":\"%s\",\"correlationId\":\"%s\",\"retryAfterSeconds\":%d,\"success\":false}",
            LocalDateTime.now(),
            status.value(),
            error,
            escapedMessage,
            path,
            correlationId,
            retryAfterSeconds
        );
        response.getWriter().write(json);
    }

    private static String resolveCorrelationId(HttpServletRequest request, HttpServletResponse response) {
        String correlationId = response.getHeader(CorrelationIdFilter.CORRELATION_ID_HEADER);
        if (correlationId == null || correlationId.isBlank()) {
            Object attr = request.getAttribute(CorrelationIdFilter.REQUEST_ATTR);
            correlationId = attr instanceof String s ? s : null;
        }
        if (correlationId == null || correlationId.isBlank()) {
            correlationId = MDC.get(CorrelationIdFilter.MDC_KEY);
        }
        return (correlationId == null || correlationId.isBlank()) ? "N/A" : correlationId;
    }
}
