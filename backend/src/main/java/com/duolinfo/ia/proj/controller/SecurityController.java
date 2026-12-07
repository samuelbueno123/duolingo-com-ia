package com.duolinfo.ia.proj.controller;

import java.security.PublicKey;
import java.time.Instant;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.duolinfo.ia.proj.config.ClientIpResolver;
import com.duolinfo.ia.proj.dto.security.SecurityDtos.EncryptedEnvelope;
import com.duolinfo.ia.proj.dto.security.SecurityDtos.SecurityHandshakeRequest;
import com.duolinfo.ia.proj.dto.security.SecurityDtos.SecurityHandshakeResponse;
import com.duolinfo.ia.proj.dto.security.SecurityDtos.ServerProof;
import com.duolinfo.ia.proj.dto.security.SecurityDtos.ServerPublicKeyResponse;
import com.duolinfo.ia.proj.service.AsymmetricCryptoService;
import com.duolinfo.ia.proj.service.ClientSecurityRegistryService;
import com.duolinfo.ia.proj.service.JwtService;
import com.duolinfo.ia.proj.service.JwtService.PublicApiTokenIssue;
import com.duolinfo.ia.proj.service.RateLimitService;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;

/**
 * Endpoints de infraestrutura de segurança assimétrica:
 * <ul>
 *   <li>Exposição das chaves públicas do servidor</li>
 *   <li>Handshake mútuo com prova SHA-256 + RSA e emissão do token JWT curto (máx. 5 min) criptografado</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/security")
@Validated
@Tag(name = "Security", description = "Handshake criptográfico e token JWT curto para APIs públicas")
public class SecurityController {

    private final AsymmetricCryptoService cryptoService;
    private final ClientSecurityRegistryService registryService;
    private final JwtService jwtService;
    private final RateLimitService rateLimitService;
    private final ClientIpResolver clientIpResolver;
    private final long publicApiTokenTtlSeconds;
    private final long clockSkewSeconds;

    public SecurityController(
            AsymmetricCryptoService cryptoService,
            ClientSecurityRegistryService registryService,
            JwtService jwtService,
            RateLimitService rateLimitService,
            ClientIpResolver clientIpResolver,
            @Value("${app.security.public-api-auth.token-ttl-seconds:300}") long publicApiTokenTtlSeconds,
            @Value("${app.security.public-api-auth.clock-skew-seconds:120}") long clockSkewSeconds) {
        this.cryptoService = cryptoService;
        this.registryService = registryService;
        this.jwtService = jwtService;
        this.rateLimitService = rateLimitService;
        this.clientIpResolver = clientIpResolver;
        this.publicApiTokenTtlSeconds = Math.max(
            10L,
            Math.min(publicApiTokenTtlSeconds, JwtService.MAX_PUBLIC_API_TOKEN_TTL_SECONDS)
        );
        this.clockSkewSeconds = Math.max(30L, clockSkewSeconds);
    }

    @GetMapping("/public-key")
    @Operation(summary = "Retorna as chaves públicas RSA-2048 do servidor e prova assinada")
    public ServerPublicKeyResponse getPublicKey() {
        long timestamp = Instant.now().toEpochMilli();
        String nonce = UUID.randomUUID().toString();
        String encPem = cryptoService.getServerEncryptionPublicKeyPem();
        String signPem = cryptoService.getServerSigningPublicKeyPem();

        String bodySha = cryptoService.sha256Hex(
            cryptoService.getServerKeyId() + "|" + encPem + "|" + signPem
        );
        String canonical = "PUBKEY|" + cryptoService.getServerKeyId() + "|" + timestamp + "|" + nonce + "|" + bodySha;
        String sha256 = cryptoService.sha256Hex(canonical);
        String signature = cryptoService.signSha256WithServerPrivateKey(canonical);

        ServerProof proof = new ServerProof(
            cryptoService.getServerKeyId(),
            timestamp,
            nonce,
            "",
            bodySha,
            "",
            sha256,
            signature
        );

        return new ServerPublicKeyResponse(
            cryptoService.getServerKeyId(),
            AsymmetricCryptoService.HYBRID_ALGORITHM + " / " + AsymmetricCryptoService.SIGNATURE_ALGORITHM,
            encPem,
            signPem,
            JwtService.MAX_PUBLIC_API_TOKEN_TTL_SECONDS,
            rateLimitService.getAccountCreationCooldownSeconds(),
            timestamp,
            proof
        );
    }

    @PostMapping("/handshake")
    @Operation(summary = "Autentica o cliente via chave pública/privada e emite JWT de no máximo 5 minutos criptografado")
    public SecurityHandshakeResponse handshake(
            @Valid @RequestBody SecurityHandshakeRequest request,
            HttpServletRequest httpRequest) {
        long nowMs = Instant.now().toEpochMilli();
        if (Math.abs(nowMs - request.timestamp()) > clockSkewSeconds * 1000L) {
            throw new ResponseStatusException(
                HttpStatus.UNAUTHORIZED,
                "Timestamp do handshake expirado ou fora da janela permitida."
            );
        }

        PublicKey clientEncKey;
        PublicKey clientSignKey;
        try {
            clientEncKey = cryptoService.parsePublicKeyPem(request.clientEncryptionPublicKeyPem());
            clientSignKey = cryptoService.parsePublicKeyPem(request.clientSigningPublicKeyPem());
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage(), ex);
        }

        String encKeyHash = cryptoService.sha256Hex(clientEncKey.getEncoded());
        String signKeyHash = cryptoService.sha256Hex(clientSignKey.getEncoded());
        String expectedKeyId = "cli-" + cryptoService.sha256Hex(encKeyHash + "|" + signKeyHash).substring(0, 16);
        if (!cryptoService.constantTimeEquals(expectedKeyId, request.clientKeyId())) {
            throw new ResponseStatusException(
                HttpStatus.UNAUTHORIZED,
                "Identificador da chave pública do cliente não corresponde às chaves enviadas."
            );
        }

        if (!registryService.consumeNonce("hs:" + request.clientKeyId(), request.nonce())) {
            throw new ResponseStatusException(
                HttpStatus.UNAUTHORIZED,
                "Nonce de handshake já utilizado (replay bloqueado)."
            );
        }

        String canonical = "HANDSHAKE|" + request.clientKeyId()
            + "|" + request.timestamp()
            + "|" + request.nonce()
            + "|" + encKeyHash
            + "|" + signKeyHash;
        String expectedSha = cryptoService.sha256Hex(canonical);
        if (!cryptoService.constantTimeEquals(expectedSha, request.sha256())) {
            throw new ResponseStatusException(
                HttpStatus.UNAUTHORIZED,
                "SHA-256 do handshake inválido."
            );
        }

        if (!cryptoService.verifySha256Signature(canonical, request.signature(), clientSignKey)) {
            throw new ResponseStatusException(
                HttpStatus.UNAUTHORIZED,
                "Assinatura do comprovante do cliente inválida para a chave pública informada."
            );
        }

        String challengeEchoHash = "";
        if (request.encryptedChallenge() != null) {
            try {
                String challenge = cryptoService.decryptWithServerPrivateKey(request.encryptedChallenge());
                challengeEchoHash = cryptoService.sha256Hex(challenge);
            } catch (IllegalArgumentException ex) {
                throw new ResponseStatusException(
                    HttpStatus.UNAUTHORIZED,
                    "Não foi possível descriptografar o desafio com a chave privada do servidor.",
                    ex
                );
            }
        }

        String clientIp = clientIpResolver.resolve(httpRequest);
        registryService.registerClient(request.clientKeyId(), clientEncKey, clientSignKey, clientIp);

        PublicApiTokenIssue tokenIssue = jwtService.generatePublicApiToken(
            request.clientKeyId(),
            clientIp,
            publicApiTokenTtlSeconds
        );
        EncryptedEnvelope encryptedToken = cryptoService.encryptForPublicKey(tokenIssue.token(), clientEncKey);

        long serverTs = Instant.now().toEpochMilli();
        String serverNonce = UUID.randomUUID().toString();
        String tokenSha256 = cryptoService.sha256Hex(tokenIssue.token());
        String cipherSha256 = cryptoService.sha256Hex(encryptedToken.ciphertext());

        String respCanonical = "HANDSHAKE_RESP|" + request.clientKeyId()
            + "|" + serverTs
            + "|" + serverNonce
            + "|" + request.nonce()
            + "|" + tokenSha256
            + "|" + cipherSha256
            + "|" + challengeEchoHash;
        String respSha256 = cryptoService.sha256Hex(respCanonical);
        String respSignature = cryptoService.signSha256WithServerPrivateKey(respCanonical);

        ServerProof serverProof = new ServerProof(
            cryptoService.getServerKeyId(),
            serverTs,
            serverNonce,
            request.nonce(),
            cipherSha256,
            tokenSha256,
            respSha256,
            respSignature
        );

        return new SecurityHandshakeResponse(
            true,
            cryptoService.getServerKeyId(),
            request.clientKeyId(),
            tokenIssue.expiresInSeconds(),
            tokenIssue.expiresAtEpochMs(),
            encryptedToken,
            serverProof
        );
    }
}
