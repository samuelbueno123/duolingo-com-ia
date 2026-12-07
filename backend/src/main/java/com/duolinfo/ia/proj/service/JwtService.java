package com.duolinfo.ia.proj.service;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.Optional;
import java.util.UUID;

import javax.crypto.SecretKey;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.duolinfo.ia.proj.entity.User;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;

@Service
public class JwtService {

    public static final long MAX_PUBLIC_API_TOKEN_TTL_SECONDS = 300L;
    private static final long ACCESS_TOKEN_LIFETIME_MILLIS = 1000L * 60 * 15;
    private static final long REFRESH_TOKEN_LIFETIME_MILLIS = 1000L * 60 * 60 * 24 * 30;

    private final SecretKey signingKey;
    private final AsymmetricCryptoService asymmetricCryptoService;

    public JwtService(String secret) {
        this(secret, null);
    }

    @Autowired
    public JwtService(
            @Value("${jwt.secret:}") String secret,
            @Autowired(required = false) AsymmetricCryptoService asymmetricCryptoService) {
        byte[] secretBytes = secret.getBytes(StandardCharsets.UTF_8);
        if (secretBytes.length < 32) {
            throw new IllegalStateException(
                "JWT_SECRET precisa conter ao menos 32 bytes aleatórios.");
        }
        this.signingKey = Keys.hmacShaKeyFor(secretBytes);
        this.asymmetricCryptoService = asymmetricCryptoService;
    }

    public String generateToken(User user, String profileType) {
        Instant issuedAt = Instant.now();
        return Jwts.builder()
            .subject(user.getEmail())
            .claim("id", user.getId())
            .claim("profileType", profileType)
            .claim("type", "access")
            .issuedAt(Date.from(issuedAt))
            .expiration(Date.from(issuedAt.plusMillis(ACCESS_TOKEN_LIFETIME_MILLIS)))
            .signWith(signingKey)
            .compact();
    }

    public String generateRefreshToken(User user) {
        Instant issuedAt = Instant.now();
        return Jwts.builder()
            .subject(user.getEmail())
            .claim("id", user.getId())
            .claim("type", "refresh")
            .issuedAt(Date.from(issuedAt))
            .expiration(Date.from(issuedAt.plusMillis(REFRESH_TOKEN_LIFETIME_MILLIS)))
            .signWith(signingKey)
            .compact();
    }

    public String generatePasswordResetToken(User user) {
        Instant issuedAt = Instant.now();
        return Jwts.builder()
            .subject(user.getEmail())
            .claim("id", user.getId())
            .claim("type", "password_reset")
            .issuedAt(Date.from(issuedAt))
            .expiration(Date.from(issuedAt.plusMillis(1000L * 60 * 15)))
            .signWith(signingKey)
            .compact();
    }

    public long getRefreshTokenLifetimeSeconds() {
        return REFRESH_TOKEN_LIFETIME_MILLIS / 1000;
    }

    public String generateToken(User user) {
        return generateToken(user, "USER");
    }

    public String getEmailFromToken(String token) {
        return getClaims(token).getSubject();
    }

    public Optional<Long> getUserIdFromToken(String token) {
        Object value = getClaims(token).get("id");
        if (value instanceof Number number) {
            return Optional.of(number.longValue());
        }
        if (value == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(Long.parseLong(value.toString()));
        } catch (NumberFormatException exception) {
            return Optional.empty();
        }
    }

    public boolean isTokenValid(String token) {
        try {
            getClaims(token);
            return true;
        } catch (RuntimeException exception) {
            return false;
        }
    }

    public boolean isAccessTokenValid(String token) {
        try {
            String type = getClaims(token).get("type", String.class);
            return type == null || "access".equals(type);
        } catch (RuntimeException exception) {
            return false;
        }
    }

    public boolean isRefreshTokenValid(String token) {
        try {
            return "refresh".equals(getClaims(token).get("type", String.class));
        } catch (RuntimeException exception) {
            return false;
        }
    }

    public boolean isPasswordResetTokenValid(String token) {
        try {
            return "password_reset".equals(getClaims(token).get("type", String.class));
        } catch (RuntimeException exception) {
            return false;
        }
    }

    public String getEmailFromPasswordResetToken(String token) {
        return getClaims(token).getSubject();
    }

    public Optional<Long> getUserIdFromPasswordResetToken(String token) {
        Object value = getClaims(token).get("id");
        if (value instanceof Number number) {
            return Optional.of(number.longValue());
        }
        if (value == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(Long.parseLong(value.toString()));
        } catch (NumberFormatException exception) {
            return Optional.empty();
        }
    }

    public PublicApiTokenIssue generatePublicApiToken(
            String clientKeyId,
            String clientIp,
            long requestedTtlSeconds) {
        if (asymmetricCryptoService == null) {
            throw new IllegalStateException("Serviço de criptografia assimétrica não disponível.");
        }
        long effectiveTtlSeconds = Math.max(
            10L,
            Math.min(requestedTtlSeconds, MAX_PUBLIC_API_TOKEN_TTL_SECONDS)
        );
        Instant issuedAt = Instant.now();
        Instant expiresAt = issuedAt.plusSeconds(effectiveTtlSeconds);
        String token = Jwts.builder()
            .id(UUID.randomUUID().toString())
            .subject(clientKeyId)
            .claim("type", "public_api")
            .claim("ip", clientIp == null ? "" : clientIp)
            .issuedAt(Date.from(issuedAt))
            .expiration(Date.from(expiresAt))
            .signWith(asymmetricCryptoService.getServerSigningPrivateKey(), Jwts.SIG.ES256)
            .compact();
        return new PublicApiTokenIssue(token, effectiveTtlSeconds, expiresAt.toEpochMilli());
    }

    public Optional<PublicApiTokenClaims> parseAndValidatePublicApiToken(String token) {
        if (asymmetricCryptoService == null || token == null || token.isBlank()) {
            return Optional.empty();
        }
        try {
            Claims claims = Jwts.parser()
                .verifyWith(asymmetricCryptoService.getServerSigningPublicKey())
                .build()
                .parseSignedClaims(token)
                .getPayload();

            if (!"public_api".equals(claims.get("type", String.class))) {
                return Optional.empty();
            }
            String clientKeyId = claims.getSubject();
            Date issuedAt = claims.getIssuedAt();
            Date expiration = claims.getExpiration();
            if (clientKeyId == null || clientKeyId.isBlank() || issuedAt == null || expiration == null) {
                return Optional.empty();
            }
            long lifetimeMillis = expiration.getTime() - issuedAt.getTime();
            if (lifetimeMillis <= 0L || lifetimeMillis > MAX_PUBLIC_API_TOKEN_TTL_SECONDS * 1000L) {
                return Optional.empty();
            }
            if (Instant.now().isAfter(expiration.toInstant())) {
                return Optional.empty();
            }
            return Optional.of(new PublicApiTokenClaims(
                clientKeyId,
                claims.getId(),
                claims.get("ip", String.class),
                issuedAt.toInstant(),
                expiration.toInstant()
            ));
        } catch (RuntimeException exception) {
            return Optional.empty();
        }
    }

    public record PublicApiTokenIssue(String token, long expiresInSeconds, long expiresAtEpochMs) {
    }

    public record PublicApiTokenClaims(
        String clientKeyId,
        String jti,
        String issuedIp,
        Instant issuedAt,
        Instant expiresAt
    ) {
    }

    private Claims getClaims(String token) {
        return Jwts.parser()
            .verifyWith(signingKey)
            .build()
            .parseSignedClaims(token)
            .getPayload();
    }
}
