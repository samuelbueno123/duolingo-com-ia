package com.duolinfo.ia.proj;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import com.duolinfo.ia.proj.config.PublicApiSecurityFilter;
import com.duolinfo.ia.proj.dto.security.SecurityDtos.ClientRequestProof;
import com.duolinfo.ia.proj.dto.security.SecurityDtos.EncryptedEnvelope;
import com.duolinfo.ia.proj.dto.security.SecurityDtos.SecurityHandshakeRequest;
import com.duolinfo.ia.proj.dto.security.SecurityDtos.SecurityHandshakeResponse;
import com.duolinfo.ia.proj.dto.security.SecurityDtos.ServerPublicKeyResponse;
import com.duolinfo.ia.proj.entity.Student;
import com.duolinfo.ia.proj.repository.StudentRepository;
import com.duolinfo.ia.proj.service.AsymmetricCryptoService;
import com.duolinfo.ia.proj.service.ClientSecurityRegistryService;
import com.duolinfo.ia.proj.service.JwtService;
import com.duolinfo.ia.proj.service.JwtService.PublicApiTokenClaims;
import com.duolinfo.ia.proj.service.RateLimitService;

import tools.jackson.databind.ObjectMapper;

@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
    "app.cors.allow-all-origins=true",
    "CORS_ALLOWED_ORIGINS=*",
    "app.security.public-api-auth.required=true",
    "app.security.public-api-auth.token-ttl-seconds=300",
    "app.security.rate-limit.enabled=true",
    "app.security.rate-limit.account-creation-cooldown-seconds=10",
    "app.security.rate-limit.duplicate-mutation-cooldown-seconds=3",
    "app.security.rate-limit.duplicate-read-max-requests=3",
    "app.security.rate-limit.duplicate-read-window-seconds=5",
    "app.security.rate-limit.global-burst-per-five-seconds=45",
    "app.security.rate-limit.global-max-requests-per-minute=180"
})
class PublicApiSecurityAndAntiDdosIntegrationTest {

    private static final byte[] KDF_DOMAIN_LABEL =
        "duolinfo-ecdh-a256gcm-v1".getBytes(StandardCharsets.UTF_8);

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private AsymmetricCryptoService cryptoService;
    @Autowired private ClientSecurityRegistryService registryService;
    @Autowired private RateLimitService rateLimitService;
    @Autowired private JwtService jwtService;
    @Autowired private StudentRepository studentRepository;
    @Autowired private PasswordEncoder passwordEncoder;

    @BeforeEach
    void resetInMemorySecurityState() {
        rateLimitService.clearAll();
        registryService.clearAll();
    }

    private record ClientSession(
        String clientKeyId,
        KeyPair encKeyPair,
        KeyPair signKeyPair,
        PublicKey serverEncPublicKey,
        PublicKey serverSignPublicKey,
        String publicApiJwt
    ) {
    }

    private ClientSession performFullHandshake(String remoteIp) throws Exception {
        MvcResult pubKeyRes = mockMvc.perform(get("/api/security/public-key")
                .with(req -> {
                    req.setRemoteAddr(remoteIp);
                    return req;
                }))
            .andExpect(status().isOk())
            .andExpect(header().exists(PublicApiSecurityFilter.HEADER_SERVER_SIGNATURE))
            .andReturn();

        ServerPublicKeyResponse serverKeyInfo = objectMapper.readValue(
            pubKeyRes.getResponse().getContentAsString(),
            ServerPublicKeyResponse.class
        );
        assertEquals(300L, serverKeyInfo.maxPublicTokenTtlSeconds());
        assertEquals(10L, serverKeyInfo.accountCreationCooldownSeconds());

        PublicKey serverEncKey = cryptoService.parsePublicKeyPem(serverKeyInfo.serverEncryptionPublicKeyPem());
        PublicKey serverSignKey = cryptoService.parsePublicKeyPem(serverKeyInfo.serverSigningPublicKeyPem());

        // Verifica assinatura do servidor na resposta /public-key
        verifyServerHeaders(pubKeyRes, "GET", "/api/security/public-key", serverSignKey);

        KeyPairGenerator kpg = KeyPairGenerator.getInstance("EC");
        kpg.initialize(new ECGenParameterSpec("secp256r1"), new SecureRandom());
        KeyPair clientEncKp = kpg.generateKeyPair();
        KeyPair clientSignKp = kpg.generateKeyPair();

        String clientEncPem = cryptoService.toPublicKeyPem(clientEncKp.getPublic());
        String clientSignPem = cryptoService.toPublicKeyPem(clientSignKp.getPublic());
        String encHash = cryptoService.sha256Hex(clientEncKp.getPublic().getEncoded());
        String signHash = cryptoService.sha256Hex(clientSignKp.getPublic().getEncoded());
        String clientKeyId = "cli-" + cryptoService.sha256Hex(encHash + "|" + signHash).substring(0, 16);

        long ts = Instant.now().toEpochMilli();
        String nonce = UUID.randomUUID().toString();
        String canonical = "HANDSHAKE|" + clientKeyId + "|" + ts + "|" + nonce + "|" + encHash + "|" + signHash;
        String sha = cryptoService.sha256Hex(canonical);
        String sig = cryptoService.signSha256(canonical, clientSignKp.getPrivate());
        EncryptedEnvelope challenge = cryptoService.encryptForPublicKey("challenge-secret-123", serverEncKey);

        SecurityHandshakeRequest hsReq = new SecurityHandshakeRequest(
            clientKeyId,
            clientEncPem,
            clientSignPem,
            ts,
            nonce,
            sha,
            sig,
            challenge
        );

        MvcResult hsRes = mockMvc.perform(post("/api/security/handshake")
                .with(req -> {
                    req.setRemoteAddr(remoteIp);
                    return req;
                })
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(hsReq)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.success", is(true)))
            .andReturn();

        verifyServerHeaders(hsRes, "POST", "/api/security/handshake", serverSignKey);

        SecurityHandshakeResponse hsBody = objectMapper.readValue(
            hsRes.getResponse().getContentAsString(),
            SecurityHandshakeResponse.class
        );
        assertTrue(hsBody.expiresInSeconds() > 0 && hsBody.expiresInSeconds() <= 300L);

        // Descriptografa o JWT emitido usando a chave privada do cliente
        String decryptedJwt = decryptWithPrivateKey(hsBody.encryptedToken(), clientEncKp.getPrivate());
        PublicApiTokenClaims claims = jwtService.parseAndValidatePublicApiToken(decryptedJwt).orElseThrow();
        assertEquals(clientKeyId, claims.clientKeyId());
        assertTrue(claims.expiresAt().toEpochMilli() - claims.issuedAt().toEpochMilli() <= 300_000L);

        // Verifica prova do servidor no corpo da resposta do handshake
        String expectedChallengeHash = cryptoService.sha256Hex("challenge-secret-123");
        String expectedRespCanonical = "HANDSHAKE_RESP|" + clientKeyId
            + "|" + hsBody.serverProof().timestamp()
            + "|" + hsBody.serverProof().nonce()
            + "|" + nonce
            + "|" + cryptoService.sha256Hex(decryptedJwt)
            + "|" + cryptoService.sha256Hex(hsBody.encryptedToken().ciphertext())
            + "|" + expectedChallengeHash;
        assertEquals(cryptoService.sha256Hex(expectedRespCanonical), hsBody.serverProof().sha256());
        assertTrue(cryptoService.verifySha256Signature(
            expectedRespCanonical,
            hsBody.serverProof().signature(),
            serverSignKey
        ));

        return new ClientSession(clientKeyId, clientEncKp, clientSignKp, serverEncKey, serverSignKey, decryptedJwt);
    }

    private ClientRequestProof buildProof(
            ClientSession session,
            String method,
            String canonicalTarget,
            byte[] cleanBodyBytes,
            PrivateKey overrideSignKey) {
        long ts = Instant.now().toEpochMilli();
        String nonce = UUID.randomUUID().toString();
        String bodySha = cryptoService.sha256Hex(cleanBodyBytes);
        String tokenSha = cryptoService.sha256Hex(session.publicApiJwt());
        EncryptedEnvelope encryptedToken = cryptoService.encryptForPublicKey(
            session.publicApiJwt(),
            session.serverEncPublicKey()
        );
        String canonical = "REQ|" + method.toUpperCase()
            + "|" + canonicalTarget
            + "|" + ts
            + "|" + nonce
            + "|" + session.clientKeyId()
            + "|" + tokenSha
            + "|" + bodySha;
        String sha = cryptoService.sha256Hex(canonical);
        PrivateKey signingKey = overrideSignKey != null ? overrideSignKey : session.signKeyPair().getPrivate();
        String sig = cryptoService.signSha256(canonical, signingKey);
        return new ClientRequestProof(session.clientKeyId(), encryptedToken, bodySha, sha, sig, ts, nonce);
    }

    private String attachProofToJsonBody(String cleanJson, ClientRequestProof proof) throws Exception {
        String proofJson = objectMapper.writeValueAsString(proof);
        if ("{}".equals(cleanJson.trim())) {
            return "{\"_clientProof\":" + proofJson + "}";
        }
        String trimmed = cleanJson.trim();
        return trimmed.substring(0, trimmed.length() - 1) + ",\"_clientProof\":" + proofJson + "}";
    }

    private void verifyServerHeaders(
            MvcResult result,
            String method,
            String canonicalTarget,
            PublicKey serverSignPublicKey) {
        String ts = result.getResponse().getHeader(PublicApiSecurityFilter.HEADER_SERVER_TIMESTAMP);
        String serverNonce = result.getResponse().getHeader(PublicApiSecurityFilter.HEADER_SERVER_NONCE);
        String bodySha = result.getResponse().getHeader(PublicApiSecurityFilter.HEADER_SERVER_BODY_SHA256);
        String sha = result.getResponse().getHeader(PublicApiSecurityFilter.HEADER_SERVER_SHA256);
        String sig = result.getResponse().getHeader(PublicApiSecurityFilter.HEADER_SERVER_SIGNATURE);
        String proofHeader = result.getResponse().getHeader(PublicApiSecurityFilter.HEADER_SERVER_PROOF);

        assertNotNull(ts);
        assertNotNull(serverNonce);
        assertNotNull(bodySha);
        assertNotNull(sha);
        assertNotNull(sig);
        assertNotNull(proofHeader);

        byte[] actualBody = result.getResponse().getContentAsByteArray();
        assertEquals(cryptoService.sha256Hex(actualBody), bodySha);

        var serverProofMap = objectMapper.readValue(
            Base64.getDecoder().decode(proofHeader),
            Map.class
        );
        String clientNonce = String.valueOf(serverProofMap.getOrDefault("clientNonce", ""));
        String canonical = "RESP|" + result.getResponse().getStatus()
            + "|" + method.toUpperCase()
            + "|" + canonicalTarget
            + "|" + ts
            + "|" + serverNonce
            + "|" + clientNonce
            + "|" + bodySha;
        assertEquals(cryptoService.sha256Hex(canonical), sha);
        assertTrue(cryptoService.verifySha256Signature(canonical, sig, serverSignPublicKey));
    }

    private static String decryptWithPrivateKey(EncryptedEnvelope envelope, PrivateKey privateKey) throws Exception {
        byte[] ephPubDer = Base64.getDecoder().decode(envelope.encryptedKey());
        byte[] iv = Base64.getDecoder().decode(envelope.iv());
        byte[] cipherBytes = Base64.getDecoder().decode(envelope.ciphertext());

        PublicKey ephPub = KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(ephPubDer));
        KeyAgreement ka = KeyAgreement.getInstance("ECDH");
        ka.init(privateKey);
        ka.doPhase(ephPub, true);
        byte[] sharedSecret = ka.generateSecret();

        MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
        sha256.update(sharedSecret);
        sha256.update(ephPubDer);
        sha256.update(KDF_DOMAIN_LABEL);
        byte[] rawAes = sha256.digest();

        Cipher aes = Cipher.getInstance("AES/GCM/NoPadding");
        aes.init(Cipher.DECRYPT_MODE, new SecretKeySpec(rawAes, "AES"), new GCMParameterSpec(128, iv));
        return new String(aes.doFinal(cipherBytes), StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("Aceita requisicoes CORS de qualquer IP de VPN ou dominio em producao com credenciais e expoe headers de prova")
    void corsAcceptsAnyVpnOrProductionOrigin() throws Exception {
        List<String> origins = List.of(
            "http://100.88.12.4:5500",
            "http://26.15.99.2:5500",
            "http://203.0.113.50:3000",
            "https://duolinfo.producao.edu.br"
        );

        for (String origin : origins) {
            mockMvc.perform(options("/api/auth/login")
                    .header(HttpHeaders.ORIGIN, origin)
                    .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "POST")
                    .header(HttpHeaders.ACCESS_CONTROL_REQUEST_HEADERS, "Authorization,Content-Type,X-Client-Proof"))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, is(origin)))
                .andExpect(header().string(HttpHeaders.ACCESS_CONTROL_ALLOW_CREDENTIALS, is("true")))
                .andExpect(header().string(HttpHeaders.ACCESS_CONTROL_EXPOSE_HEADERS, containsString("X-Server-Proof")));
        }
    }

    @Test
    @DisplayName("APIs publicas sem JWT de usuario bloqueiam acesso sem token curto e comprovante criptografico")
    void publicApisRejectMissingPublicTokenAndProof() throws Exception {
        mockMvc.perform(get("/api/catalog/languages"))
            .andExpect(status().isUnauthorized())
            .andExpect(header().string(PublicApiSecurityFilter.HEADER_CLIENT_TOKEN_REQUIRED, is("true")))
            .andExpect(header().string(PublicApiSecurityFilter.HEADER_REHANDSHAKE_REQUIRED, is("true")));

        mockMvc.perform(post("/api/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"x@y.com\",\"password\":\"123456\"}"))
            .andExpect(status().isUnauthorized())
            .andExpect(header().string(PublicApiSecurityFilter.HEADER_CLIENT_TOKEN_REQUIRED, is("true")));
    }

    @Test
    @DisplayName("Handshake, JWT maximo de 5 min, criptografia bidirecional e comprovante SHA no corpo funcionam de ponta a ponta")
    void endToEndAsymmetricCryptoAndBodyProofWorksAndRejectsTampering() throws Exception {
        String ip = "198.51.100.20";
        ClientSession session = performFullHandshake(ip);

        // Wrong private key cannot decrypt the server's encrypted token
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("EC");
        kpg.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair wrongKeyPair = kpg.generateKeyPair();
        EncryptedEnvelope serverTokenEnvelope = cryptoService.encryptForPublicKey(
            session.publicApiJwt(),
            session.encKeyPair().getPublic()
        );
        assertThrows(
            Exception.class,
            () -> decryptWithPrivateKey(serverTokenEnvelope, wrongKeyPair.getPrivate())
        );

        // GET /api/catalog/languages com X-Client-Proof -> 200 OK e X-Server-Signature válido
        ClientRequestProof getProof = buildProof(session, "GET", "/api/catalog/languages", new byte[0], null);
        String getProofHeader = Base64.getEncoder().encodeToString(
            objectMapper.writeValueAsString(getProof).getBytes(StandardCharsets.UTF_8)
        );
        MvcResult catRes = mockMvc.perform(get("/api/catalog/languages")
                .with(req -> {
                    req.setRemoteAddr(ip);
                    return req;
                })
                .header(PublicApiSecurityFilter.HEADER_CLIENT_PROOF, getProofHeader))
            .andExpect(status().isOk())
            .andReturn();
        verifyServerHeaders(catRes, "GET", "/api/catalog/languages", session.serverSignPublicKey());

        // POST /api/auth/login com comprovante _clientProof NO CORPO da requisição -> controller recebe JSON limpo
        String sfx = String.valueOf(System.nanoTime());
        Student student = new Student();
        student.setName("Aluno Crypto");
        student.setEmail("crypto_" + sfx + "@duolinfo.test");
        student.setPasswordHash(passwordEncoder.encode("SenhaForte123!"));
        studentRepository.saveAndFlush(student);

        String cleanLoginJson = objectMapper.writeValueAsString(
            Map.of("email", student.getEmail(), "password", "SenhaForte123!")
        );
        ClientRequestProof loginProof = buildProof(
            session,
            "POST",
            "/api/auth/login",
            cleanLoginJson.getBytes(StandardCharsets.UTF_8),
            null
        );
        String signedLoginBody = attachProofToJsonBody(cleanLoginJson, loginProof);

        MvcResult loginRes = mockMvc.perform(post("/api/auth/login")
                .with(req -> {
                    req.setRemoteAddr(ip);
                    return req;
                })
                .contentType(MediaType.APPLICATION_JSON)
                .content(signedLoginBody))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.token", notNullValue()))
            .andExpect(jsonPath("$.user.email", is(student.getEmail())))
            .andReturn();
        verifyServerHeaders(loginRes, "POST", "/api/auth/login", session.serverSignPublicKey());

        // Replay do mesmo nonce deve ser bloqueado
        mockMvc.perform(post("/api/auth/login")
                .with(req -> {
                    req.setRemoteAddr("198.51.100.21");
                    return req;
                })
                .contentType(MediaType.APPLICATION_JSON)
                .content(signedLoginBody))
            .andExpect(status().isUnauthorized());

        // Corpo adulterado após assinatura deve ser bloqueado
        String tamperedClean = objectMapper.writeValueAsString(
            Map.of("email", "hacker@duolinfo.test", "password", "SenhaForte123!")
        );
        String tamperedSignedBody = attachProofToJsonBody(tamperedClean, loginProof);
        mockMvc.perform(post("/api/auth/login")
                .with(req -> {
                    req.setRemoteAddr("198.51.100.22");
                    return req;
                })
                .contentType(MediaType.APPLICATION_JSON)
                .content(tamperedSignedBody))
            .andExpect(status().isUnauthorized());

        // Assinatura feita por chave privada errada (não corresponde à chave pública registrada) deve ser bloqueada
        String otherLoginJson = objectMapper.writeValueAsString(
            Map.of("email", student.getEmail(), "password", "OutraSenha123!")
        );
        ClientRequestProof forgedProof = buildProof(
            session,
            "POST",
            "/api/auth/login",
            otherLoginJson.getBytes(StandardCharsets.UTF_8),
            wrongKeyPair.getPrivate()
        );
        mockMvc.perform(post("/api/auth/login")
                .with(req -> {
                    req.setRemoteAddr("198.51.100.23");
                    return req;
                })
                .contentType(MediaType.APPLICATION_JSON)
                .content(attachProofToJsonBody(otherLoginJson, forgedProof)))
            .andExpect(status().isUnauthorized());

        // Token public_api nunca ultrapassa 5 min (300s) mesmo se solicitado > 300s
        var cappedIssue = jwtService.generatePublicApiToken(session.clientKeyId(), ip, 9999L);
        assertEquals(300L, cappedIssue.expiresInSeconds());
        assertFalse(jwtService.parseAndValidatePublicApiToken(jwtService.generateToken(student, "STUDENT")).isPresent());
    }

    @Test
    @DisplayName("Criacao de conta e bloqueada apos 1 requisicao a cada 10s por IP e permitida para outro IP")
    void accountCreationIsLimitedToOnceEveryTenSecondsPerIp() throws Exception {
        String ipA = "203.0.113.100";
        String ipB = "203.0.113.101";
        ClientSession sessionA = performFullHandshake(ipA);
        ClientSession sessionB = performFullHandshake(ipB);

        String sfx = String.valueOf(System.nanoTime());
        String firstBody = objectMapper.writeValueAsString(Map.of(
            "name", "Primeiro Aluno",
            "email", "acct1_" + sfx + "@duolinfo.test",
            "password", "Senha123!",
            "gender", "MASCULINO",
            "languages", List.of(Map.of("languageName", "Inglês", "level", "Básico", "score", 0))
        ));
        ClientRequestProof p1 = buildProof(sessionA, "POST", "/api/students", firstBody.getBytes(StandardCharsets.UTF_8), null);

        mockMvc.perform(post("/api/students")
                .with(req -> {
                    req.setRemoteAddr(ipA);
                    return req;
                })
                .contentType(MediaType.APPLICATION_JSON)
                .content(attachProofToJsonBody(firstBody, p1)))
            .andExpect(status().isCreated());

        // Segunda criação em menos de 10s pelo mesmo IP A -> 429 Too Many Requests
        String secondBody = objectMapper.writeValueAsString(Map.of(
            "name", "Segundo Aluno",
            "email", "acct2_" + sfx + "@duolinfo.test",
            "password", "Senha123!",
            "gender", "FEMININO",
            "languages", List.of(Map.of("languageName", "Inglês", "level", "Básico", "score", 0))
        ));
        ClientRequestProof p2 = buildProof(sessionA, "POST", "/api/students", secondBody.getBytes(StandardCharsets.UTF_8), null);

        mockMvc.perform(post("/api/students")
                .with(req -> {
                    req.setRemoteAddr(ipA);
                    return req;
                })
                .contentType(MediaType.APPLICATION_JSON)
                .content(attachProofToJsonBody(secondBody, p2)))
            .andExpect(status().isTooManyRequests())
            .andExpect(header().exists(HttpHeaders.RETRY_AFTER));

        // Outro IP (ipB) consegue criar normalmente -> 201 Created
        String ipBBody = objectMapper.writeValueAsString(Map.of(
            "name", "Terceiro Aluno",
            "email", "acct3_" + sfx + "@duolinfo.test",
            "password", "Senha123!",
            "gender", "MASCULINO",
            "languages", List.of(Map.of("languageName", "Espanhol", "level", "Básico", "score", 0))
        ));
        ClientRequestProof pB = buildProof(sessionB, "POST", "/api/students", ipBBody.getBytes(StandardCharsets.UTF_8), null);

        mockMvc.perform(post("/api/students")
                .with(req -> {
                    req.setRemoteAddr(ipB);
                    return req;
                })
                .contentType(MediaType.APPLICATION_JSON)
                .content(attachProofToJsonBody(ipBBody, pB)))
            .andExpect(status().isCreated());
    }

    @Test
    @DisplayName("Requisicoes repetidas das mesmas coisas sao bloqueadas apos o limite temporal")
    void repeatedIdenticalRequestsAreThrottledWithTimeLimits() throws Exception {
        String ip = "203.0.113.200";
        ClientSession session = performFullHandshake(ip);

        // 3 GETs idênticos em /api/institutions passam; o 4º no intervalo de 5s -> 429
        for (int i = 1; i <= 3; i++) {
            ClientRequestProof proof = buildProof(session, "GET", "/api/institutions", new byte[0], null);
            String header = Base64.getEncoder().encodeToString(
                objectMapper.writeValueAsString(proof).getBytes(StandardCharsets.UTF_8)
            );
            mockMvc.perform(get("/api/institutions")
                    .with(req -> {
                        req.setRemoteAddr(ip);
                        return req;
                    })
                    .header(PublicApiSecurityFilter.HEADER_CLIENT_PROOF, header))
                .andExpect(status().isOk());
        }

        ClientRequestProof fourthProof = buildProof(session, "GET", "/api/institutions", new byte[0], null);
        String fourthHeader = Base64.getEncoder().encodeToString(
            objectMapper.writeValueAsString(fourthProof).getBytes(StandardCharsets.UTF_8)
        );
        mockMvc.perform(get("/api/institutions")
                .with(req -> {
                    req.setRemoteAddr(ip);
                    return req;
                })
                .header(PublicApiSecurityFilter.HEADER_CLIENT_PROOF, fourthHeader))
            .andExpect(status().isTooManyRequests())
            .andExpect(header().exists(HttpHeaders.RETRY_AFTER));

        // Mutação idêntica repetida dentro de 3s -> 2ª requisição bloqueada com 429
        String sameLoginJson = objectMapper.writeValueAsString(
            Map.of("email", "repeat@duolinfo.test", "password", "WrongPass123")
        );
        ClientRequestProof m1 = buildProof(session, "POST", "/api/auth/login", sameLoginJson.getBytes(StandardCharsets.UTF_8), null);
        mockMvc.perform(post("/api/auth/login")
                .with(req -> {
                    req.setRemoteAddr(ip);
                    return req;
                })
                .contentType(MediaType.APPLICATION_JSON)
                .content(attachProofToJsonBody(sameLoginJson, m1)))
            .andExpect(status().isUnauthorized()); // credenciais inválidas, mas passou pelo rate limit

        ClientRequestProof m2 = buildProof(session, "POST", "/api/auth/login", sameLoginJson.getBytes(StandardCharsets.UTF_8), null);
        mockMvc.perform(post("/api/auth/login")
                .with(req -> {
                    req.setRemoteAddr(ip);
                    return req;
                })
                .contentType(MediaType.APPLICATION_JSON)
                .content(attachProofToJsonBody(sameLoginJson, m2)))
            .andExpect(status().isTooManyRequests())
            .andExpect(header().exists(HttpHeaders.RETRY_AFTER));
    }
}
