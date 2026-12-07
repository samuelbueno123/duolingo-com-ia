package com.duolinfo.ia.proj.service;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Objects;

import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.duolinfo.ia.proj.dto.security.SecurityDtos.EncryptedEnvelope;

/**
 * Gerencia pares de chaves assimétricas EC P-256 (secp256r1) do servidor e provê:
 * <ul>
 *   <li>Criptografia híbrida ECDH-ES (P-256) + SHA-256 KDF + AES-256-GCM para tokens em trânsito</li>
 *   <li>Assinatura SHA256withECDSAinP1363Format (64 bytes r||s) e verificação com chave pública do remetente</li>
 *   <li>Compatibilidade binária com WebCrypto (HTTPS/localhost) e PointyCastle (HTTP/VPN/Mobile/Desktop)</li>
 * </ul>
 */
@Service
public class AsymmetricCryptoService {

    public static final String HYBRID_ALGORITHM = "ECDH-ES+A256GCM";
    public static final String SIGNATURE_ALGORITHM = "SHA256withECDSAinP1363Format";
    private static final String EC_CURVE_NAME = "secp256r1";
    private static final byte[] KDF_DOMAIN_LABEL = "duolinfo-ecdh-a256gcm-v1".getBytes(StandardCharsets.UTF_8);
    private static final int GCM_IV_LENGTH_BYTES = 12;
    private static final int GCM_TAG_LENGTH_BITS = 128;

    private final SecureRandom secureRandom = new SecureRandom();
    private final KeyPair serverEncryptionKeyPair;
    private final KeyPair serverSigningKeyPair;
    private final String serverKeyId;

    public AsymmetricCryptoService(
            @Value("${app.security.crypto.server-encryption-private-key:}") String encPrivPem,
            @Value("${app.security.crypto.server-encryption-public-key:}") String encPubPem,
            @Value("${app.security.crypto.server-signing-private-key:}") String signPrivPem,
            @Value("${app.security.crypto.server-signing-public-key:}") String signPubPem) {
        this.serverEncryptionKeyPair = loadOrGenerateKeyPair(encPrivPem, encPubPem);
        this.serverSigningKeyPair = loadOrGenerateKeyPair(signPrivPem, signPubPem);
        String encHash = sha256Hex(serverEncryptionKeyPair.getPublic().getEncoded());
        String signHash = sha256Hex(serverSigningKeyPair.getPublic().getEncoded());
        this.serverKeyId = "srv-" + sha256Hex(encHash + "|" + signHash).substring(0, 16);
    }

    public String getServerKeyId() {
        return serverKeyId;
    }

    public PublicKey getServerEncryptionPublicKey() {
        return serverEncryptionKeyPair.getPublic();
    }

    public PrivateKey getServerEncryptionPrivateKey() {
        return serverEncryptionKeyPair.getPrivate();
    }

    public PublicKey getServerSigningPublicKey() {
        return serverSigningKeyPair.getPublic();
    }

    public PrivateKey getServerSigningPrivateKey() {
        return serverSigningKeyPair.getPrivate();
    }

    public String getServerEncryptionPublicKeyPem() {
        return toPublicKeyPem(serverEncryptionKeyPair.getPublic());
    }

    public String getServerSigningPublicKeyPem() {
        return toPublicKeyPem(serverSigningKeyPair.getPublic());
    }

    public String toPublicKeyPem(PublicKey publicKey) {
        String base64 = Base64.getMimeEncoder(64, new byte[] { '\n' })
            .encodeToString(publicKey.getEncoded());
        return "-----BEGIN PUBLIC KEY-----\n" + base64 + "\n-----END PUBLIC KEY-----";
    }

    public PublicKey parsePublicKeyPem(String pemOrBase64) {
        if (pemOrBase64 == null || pemOrBase64.isBlank()) {
            throw new IllegalArgumentException("Chave pública EC ausente.");
        }
        try {
            byte[] der = decodePemBytes(pemOrBase64, "PUBLIC KEY");
            KeyFactory keyFactory = KeyFactory.getInstance("EC");
            PublicKey key = keyFactory.generatePublic(new X509EncodedKeySpec(der));
            if (!(key instanceof ECPublicKey ecKey)
                    || ecKey.getParams() == null
                    || ecKey.getParams().getCurve().getField().getFieldSize() != 256) {
                throw new IllegalArgumentException("A chave pública deve usar a curva P-256 (256 bits).");
            }
            return key;
        } catch (GeneralSecurityException | IllegalArgumentException ex) {
            throw new IllegalArgumentException("Chave pública EC P-256 inválida: " + ex.getMessage(), ex);
        }
    }

    public EncryptedEnvelope encryptForPublicKey(String plaintext, PublicKey recipientPublicKey) {
        Objects.requireNonNull(plaintext, "plaintext");
        Objects.requireNonNull(recipientPublicKey, "recipientPublicKey");
        try {
            KeyPair ephemeral = generateEcP256KeyPair();
            byte[] ephPubDer = ephemeral.getPublic().getEncoded();
            SecretKey aesKey = deriveEcdhAesKey(ephemeral.getPrivate(), recipientPublicKey, ephPubDer);

            byte[] iv = new byte[GCM_IV_LENGTH_BYTES];
            secureRandom.nextBytes(iv);

            Cipher aesCipher = Cipher.getInstance("AES/GCM/NoPadding");
            aesCipher.init(Cipher.ENCRYPT_MODE, aesKey, new GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv));
            byte[] ciphertext = aesCipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));

            Base64.Encoder b64 = Base64.getEncoder();
            return new EncryptedEnvelope(
                HYBRID_ALGORITHM,
                b64.encodeToString(ephPubDer),
                b64.encodeToString(iv),
                b64.encodeToString(ciphertext)
            );
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Falha ao criptografar envelope com chave pública EC.", ex);
        }
    }

    public String decryptWithServerPrivateKey(EncryptedEnvelope envelope) {
        if (envelope == null || !HYBRID_ALGORITHM.equals(envelope.alg())) {
            throw new IllegalArgumentException("Algoritmo de criptografia assimétrica não suportado.");
        }
        try {
            Base64.Decoder decoder = Base64.getDecoder();
            byte[] ephPubDer = decoder.decode(envelope.encryptedKey());
            byte[] iv = decoder.decode(envelope.iv());
            byte[] ciphertext = decoder.decode(envelope.ciphertext());
            if (iv.length != GCM_IV_LENGTH_BYTES) {
                throw new IllegalArgumentException("Tamanho de IV AES-GCM inválido.");
            }

            PublicKey ephPub = KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(ephPubDer));
            SecretKey aesKey = deriveEcdhAesKey(serverEncryptionKeyPair.getPrivate(), ephPub, ephPubDer);

            Cipher aesCipher = Cipher.getInstance("AES/GCM/NoPadding");
            aesCipher.init(Cipher.DECRYPT_MODE, aesKey, new GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv));
            byte[] plainBytes = aesCipher.doFinal(ciphertext);
            return new String(plainBytes, StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException ex) {
            throw new IllegalArgumentException("Falha ao descriptografar token com a chave privada do servidor.", ex);
        }
    }

    public String signSha256WithServerPrivateKey(String canonicalMessage) {
        return signSha256(canonicalMessage, serverSigningKeyPair.getPrivate());
    }

    public String signSha256(String canonicalMessage, PrivateKey privateKey) {
        try {
            Signature signature = Signature.getInstance(SIGNATURE_ALGORITHM);
            signature.initSign(privateKey, secureRandom);
            signature.update(canonicalMessage.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(signature.sign());
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Falha ao assinar comprovante SHA256withECDSA.", ex);
        }
    }

    public boolean verifySha256Signature(String canonicalMessage, String signatureBase64, PublicKey publicKey) {
        if (canonicalMessage == null || signatureBase64 == null || signatureBase64.isBlank() || publicKey == null) {
            return false;
        }
        try {
            byte[] sigBytes = Base64.getDecoder().decode(signatureBase64.trim());
            Signature signature = Signature.getInstance(SIGNATURE_ALGORITHM);
            signature.initVerify(publicKey);
            signature.update(canonicalMessage.getBytes(StandardCharsets.UTF_8));
            return signature.verify(sigBytes);
        } catch (GeneralSecurityException | IllegalArgumentException ex) {
            return false;
        }
    }

    public String sha256Hex(String utf8) {
        return sha256Hex((utf8 == null ? "" : utf8).getBytes(StandardCharsets.UTF_8));
    }

    public String sha256Hex(byte[] data) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(data == null ? new byte[0] : data);
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 indisponível.", ex);
        }
    }

    public boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return MessageDigest.isEqual(
            a.getBytes(StandardCharsets.UTF_8),
            b.getBytes(StandardCharsets.UTF_8)
        );
    }

    private static SecretKey deriveEcdhAesKey(
            PrivateKey privateKey,
            PublicKey peerPublicKey,
            byte[] ephPubDer) throws GeneralSecurityException {
        KeyAgreement ka = KeyAgreement.getInstance("ECDH");
        ka.init(privateKey);
        ka.doPhase(peerPublicKey, true);
        byte[] sharedSecret = ka.generateSecret();

        MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
        sha256.update(sharedSecret);
        sha256.update(ephPubDer);
        sha256.update(KDF_DOMAIN_LABEL);
        return new SecretKeySpec(sha256.digest(), "AES");
    }

    private KeyPair loadOrGenerateKeyPair(String privatePem, String publicPem) {
        if (privatePem != null && !privatePem.isBlank() && publicPem != null && !publicPem.isBlank()) {
            try {
                KeyFactory keyFactory = KeyFactory.getInstance("EC");
                PrivateKey privateKey = keyFactory.generatePrivate(
                    new PKCS8EncodedKeySpec(decodePemBytes(privatePem, "PRIVATE KEY"))
                );
                PublicKey publicKey = parsePublicKeyPem(publicPem);
                return new KeyPair(publicKey, privateKey);
            } catch (GeneralSecurityException ex) {
                throw new IllegalStateException("Par de chaves EC P-256 configurado em ambiente é inválido.", ex);
            }
        }
        return generateEcP256KeyPair();
    }

    private KeyPair generateEcP256KeyPair() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(new ECGenParameterSpec(EC_CURVE_NAME), secureRandom);
            return generator.generateKeyPair();
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Gerador EC P-256 indisponível.", ex);
        }
    }

    private static byte[] decodePemBytes(String pemOrBase64, String label) {
        String normalized = pemOrBase64
            .replace("-----BEGIN " + label + "-----", "")
            .replace("-----END " + label + "-----", "")
            .replaceAll("\\s+", "");
        return Base64.getDecoder().decode(normalized);
    }
}
