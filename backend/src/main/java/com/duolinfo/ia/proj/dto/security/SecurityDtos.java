package com.duolinfo.ia.proj.dto.security;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

/**
 * Contratos de criptografia assimétrica, handshake e prova de integridade entre servidor e frontend.
 */
public final class SecurityDtos {

    private SecurityDtos() {
    }

    /**
     * Envelope híbrido criptografado com RSA-OAEP-256 + AES-256-GCM.
     * Somente quem possui a chave privada correspondente consegue descriptografar a chave AES e o conteúdo.
     */
    public record EncryptedEnvelope(
        @NotBlank String alg,
        @NotBlank String encryptedKey,
        @NotBlank String iv,
        @NotBlank String ciphertext
    ) {
    }

    /**
     * Comprovante de quem enviou uma requisição, embutido no corpo JSON (_clientProof)
     * ou no cabeçalho X-Client-Proof (requisições sem corpo).
     */
    public record ClientRequestProof(
        @NotBlank String keyId,
        @NotNull @Valid EncryptedEnvelope encryptedToken,
        @NotBlank String bodySha256,
        @NotBlank String sha256,
        @NotBlank String signature,
        @NotNull Long timestamp,
        @NotBlank String nonce
    ) {
    }

    /**
     * Comprovante criptográfico assinado com a chave privada do servidor.
     */
    public record ServerProof(
        String keyId,
        long timestamp,
        String nonce,
        String clientNonce,
        String bodySha256,
        String tokenSha256,
        String sha256,
        String signature
    ) {
    }

    public record ServerPublicKeyResponse(
        String keyId,
        String algorithm,
        String serverEncryptionPublicKeyPem,
        String serverSigningPublicKeyPem,
        long maxPublicTokenTtlSeconds,
        long accountCreationCooldownSeconds,
        long serverTimeEpochMs,
        ServerProof serverProof
    ) {
    }

    public record SecurityHandshakeRequest(
        @NotBlank String clientKeyId,
        @NotBlank String clientEncryptionPublicKeyPem,
        @NotBlank String clientSigningPublicKeyPem,
        @NotNull Long timestamp,
        @NotBlank String nonce,
        @NotBlank String sha256,
        @NotBlank String signature,
        @Valid EncryptedEnvelope encryptedChallenge
    ) {
    }

    public record SecurityHandshakeResponse(
        boolean success,
        String keyId,
        String clientKeyId,
        long expiresInSeconds,
        long expiresAtEpochMs,
        EncryptedEnvelope encryptedToken,
        ServerProof serverProof
    ) {
    }
}
