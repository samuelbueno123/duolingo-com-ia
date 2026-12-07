package com.duolinfo.ia.proj.service;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Serviço anti-DDoS e de controle de taxa em memória com limites rígidos de capacidade.
 * <p>Regras aplicadas:</p>
 * <ul>
 *   <li>Criação de conta: no máximo 1 requisição a cada 10s por IP</li>
 *   <li>Requisições repetidas idênticas: limite temporal por método, rota, query e hash SHA-256 do corpo</li>
 *   <li>Limites de rajada e janela móvel por IP (handshake, autenticação, rotas públicas e API global)</li>
 * </ul>
 */
@Service
public class RateLimitService {

    private static final int MAX_BUCKETS = 50_000;

    private final boolean enabled;
    private final int globalMaxRequestsPerMinute;
    private final int globalBurstPerFiveSeconds;
    private final long accountCreationCooldownSeconds;
    private final long duplicateMutationCooldownSeconds;
    private final int duplicateReadMaxRequests;
    private final long duplicateReadWindowSeconds;

    private final ConcurrentHashMap<String, Instant> cooldownTimestamps = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, SlidingWindow> slidingWindows = new ConcurrentHashMap<>();
    private final AtomicInteger opsCounter = new AtomicInteger();

    public RateLimitService(
            @Value("${app.security.rate-limit.enabled:true}") boolean enabled,
            @Value("${app.security.rate-limit.global-max-requests-per-minute:180}") int globalMaxRequestsPerMinute,
            @Value("${app.security.rate-limit.global-burst-per-five-seconds:45}") int globalBurstPerFiveSeconds,
            @Value("${app.security.rate-limit.account-creation-cooldown-seconds:10}") long accountCreationCooldownSeconds,
            @Value("${app.security.rate-limit.duplicate-mutation-cooldown-seconds:3}") long duplicateMutationCooldownSeconds,
            @Value("${app.security.rate-limit.duplicate-read-max-requests:3}") int duplicateReadMaxRequests,
            @Value("${app.security.rate-limit.duplicate-read-window-seconds:5}") long duplicateReadWindowSeconds) {
        this.enabled = enabled;
        this.globalMaxRequestsPerMinute = Math.max(10, globalMaxRequestsPerMinute);
        this.globalBurstPerFiveSeconds = Math.max(5, globalBurstPerFiveSeconds);
        this.accountCreationCooldownSeconds = Math.max(10L, accountCreationCooldownSeconds);
        this.duplicateMutationCooldownSeconds = Math.max(1L, duplicateMutationCooldownSeconds);
        this.duplicateReadMaxRequests = Math.max(1, duplicateReadMaxRequests);
        this.duplicateReadWindowSeconds = Math.max(1L, duplicateReadWindowSeconds);
    }

    public record RateLimitDecision(
        boolean allowed,
        long retryAfterSeconds,
        String reason,
        int limit,
        int remaining
    ) {
        public static RateLimitDecision allow(int limit, int remaining) {
            return new RateLimitDecision(true, 0L, null, limit, Math.max(0, remaining));
        }

        public static RateLimitDecision deny(long retryAfterSeconds, String reason, int limit) {
            return new RateLimitDecision(false, Math.max(1L, retryAfterSeconds), reason, limit, 0);
        }
    }

    private static final class SlidingWindow {
        private final Deque<Instant> timestamps = new ArrayDeque<>();
        private Instant lastSeen = Instant.now();

        synchronized RateLimitResult tryAcquire(Instant now, Duration window, int maxRequests) {
            Instant cutoff = now.minus(window);
            while (!timestamps.isEmpty() && timestamps.peekFirst().isBefore(cutoff)) {
                timestamps.removeFirst();
            }
            lastSeen = now;
            if (timestamps.size() >= maxRequests) {
                Instant oldest = timestamps.peekFirst();
                long waitSeconds = Math.max(1L, Duration.between(now, oldest.plus(window)).toSeconds() + 1L);
                return new RateLimitResult(false, waitSeconds, 0);
            }
            timestamps.addLast(now);
            return new RateLimitResult(true, 0L, maxRequests - timestamps.size());
        }

        synchronized boolean isStale(Instant cutoff) {
            return lastSeen.isBefore(cutoff);
        }
    }

    private record RateLimitResult(boolean allowed, long retryAfterSeconds, int remaining) {
    }

    public boolean isEnabled() {
        return enabled;
    }

    public long getAccountCreationCooldownSeconds() {
        return accountCreationCooldownSeconds;
    }

    public RateLimitDecision checkRequest(
            String clientIp,
            String actorKey,
            String method,
            String canonicalTarget,
            String bodySha256) {
        if (!enabled) {
            return RateLimitDecision.allow(globalMaxRequestsPerMinute, globalMaxRequestsPerMinute);
        }

        Instant now = Instant.now();
        maybePrune(now);

        String path = stripQuery(canonicalTarget);
        String upperMethod = method == null ? "GET" : method.toUpperCase();

        // 1. Regra estrita: criação de conta somente 1x a cada 10s por IP
        if ("POST".equals(upperMethod) && isAccountCreationPath(path)) {
            RateLimitDecision accountDecision = checkCooldown(
                "acct:" + clientIp,
                now,
                Duration.ofSeconds(accountCreationCooldownSeconds),
                "Criação de conta limitada a 1 requisição a cada " + accountCreationCooldownSeconds + " segundos por IP."
            );
            if (!accountDecision.allowed()) {
                return accountDecision;
            }
        }

        // 2. Limite anti-DDoS global por IP (rajada de 5s e taxa sustentada de 60s)
        if (!path.startsWith("/media/")) {
            RateLimitDecision burstDecision = checkWindow(
                "burst5s:" + clientIp,
                now,
                Duration.ofSeconds(5),
                globalBurstPerFiveSeconds,
                "Muitas requisições simultâneas deste IP. Aguarde alguns instantes."
            );
            if (!burstDecision.allowed()) {
                return burstDecision;
            }
        }

        int minuteLimit = path.startsWith("/media/") ? Math.max(300, globalMaxRequestsPerMinute * 2) : globalMaxRequestsPerMinute;
        RateLimitDecision globalMinuteDecision = checkWindow(
            "global60s:" + clientIp,
            now,
            Duration.ofSeconds(60),
            minuteLimit,
            "Limite global de requisições por minuto atingido para este IP."
        );
        if (!globalMinuteDecision.allowed()) {
            return globalMinuteDecision;
        }

        // 3. Limites específicos por categoria de endpoint público / segurança
        if ("POST".equals(upperMethod) && "/api/security/handshake".equals(path)) {
            RateLimitDecision handshakeLimit = checkWindow(
                "handshake60s:" + clientIp,
                now,
                Duration.ofSeconds(60),
                15,
                "Muitas tentativas de handshake de segurança. Tente novamente em instantes."
            );
            if (!handshakeLimit.allowed()) {
                return handshakeLimit;
            }
        } else if ("GET".equals(upperMethod) && "/api/security/public-key".equals(path)) {
            RateLimitDecision pubKeyLimit = checkWindow(
                "pubkey60s:" + clientIp,
                now,
                Duration.ofSeconds(60),
                30,
                "Muitas consultas à chave pública do servidor. Tente novamente em instantes."
            );
            if (!pubKeyLimit.allowed()) {
                return pubKeyLimit;
            }
        } else if ("POST".equals(upperMethod) && ("/api/auth/forgot-password".equals(path) || "/api/auth/reset-password".equals(path))) {
            RateLimitDecision resetLimit = checkWindow(
                "pwdreset60s:" + clientIp,
                now,
                Duration.ofSeconds(60),
                6,
                "Muitas solicitações de recuperação/redefinição de senha deste IP."
            );
            if (!resetLimit.allowed()) {
                return resetLimit;
            }
        } else if ("POST".equals(upperMethod) && "/api/institutions/requests".equals(path)) {
            RateLimitDecision instReqCooldown = checkCooldown(
                "instreq:" + clientIp,
                now,
                Duration.ofSeconds(10),
                "Aguarde 10 segundos antes de enviar outra solicitação de instituição."
            );
            if (!instReqCooldown.allowed()) {
                return instReqCooldown;
            }
        } else if ("POST".equals(upperMethod) && ("/api/auth/login".equals(path) || "/api/auth/google".equals(path))) {
            RateLimitDecision authLimit = checkWindow(
                "auth60s:" + clientIp,
                now,
                Duration.ofSeconds(60),
                20,
                "Muitas tentativas de autenticação deste IP. Aguarde antes de tentar novamente."
            );
            if (!authLimit.allowed()) {
                return authLimit;
            }
        }

        // 4. Regra: requisições repetidas idênticas devem ter limites de tempo
        if (!"/api/realtime/stream".equals(path) && !path.startsWith("/media/") && !"/api/security/public-key".equals(path)) {
            String effectiveActor = (actorKey != null && !actorKey.isBlank()) ? actorKey : clientIp;
            String signatureKey = upperMethod + "|" + canonicalTarget + "|" + (bodySha256 == null ? "" : bodySha256);

            if ("GET".equals(upperMethod) || "HEAD".equals(upperMethod)) {
                RateLimitDecision dupRead = checkWindow(
                    "dupget:" + effectiveActor + "|" + signatureKey,
                    now,
                    Duration.ofSeconds(duplicateReadWindowSeconds),
                    duplicateReadMaxRequests,
                    "Requisições repetidas idênticas em intervalo muito curto. Aguarde antes de consultar novamente."
                );
                if (!dupRead.allowed()) {
                    return dupRead;
                }
            } else if (!isAccountCreationPath(path) && !"/api/security/handshake".equals(path)) {
                long mutationCooldown = isSensitiveAuthMutation(path)
                    ? Math.max(10L, duplicateMutationCooldownSeconds)
                    : duplicateMutationCooldownSeconds;
                String dupActor = isSensitiveAuthMutation(path) ? clientIp : effectiveActor;
                RateLimitDecision dupMutation = checkCooldown(
                    "dupmut:" + dupActor + "|" + signatureKey,
                    now,
                    Duration.ofSeconds(mutationCooldown),
                    "Requisição idêntica repetida em intervalo muito curto. Aguarde " + mutationCooldown + " segundo(s)."
                );
                if (!dupMutation.allowed()) {
                    return dupMutation;
                }
            }
        }

        return globalMinuteDecision;
    }

    public void clearAll() {
        cooldownTimestamps.clear();
        slidingWindows.clear();
    }

    private RateLimitDecision checkCooldown(String key, Instant now, Duration cooldown, String message) {
        if (cooldownTimestamps.size() >= MAX_BUCKETS && !cooldownTimestamps.containsKey(key)) {
            pruneExpiredCooldowns(now);
            if (cooldownTimestamps.size() >= MAX_BUCKETS) {
                evictOldest(cooldownTimestamps, 500);
            }
        }

        final long[] retrySeconds = { 0L };
        cooldownTimestamps.compute(key, (k, blockedUntil) -> {
            if (blockedUntil != null && blockedUntil.isAfter(now)) {
                long remainingMs = Duration.between(now, blockedUntil).toMillis();
                retrySeconds[0] = Math.max(1L, (remainingMs + 999L) / 1000L);
                return blockedUntil;
            }
            return now.plus(cooldown);
        });

        if (retrySeconds[0] > 0L) {
            return RateLimitDecision.deny(retrySeconds[0], message, 1);
        }
        return RateLimitDecision.allow(1, 0);
    }

    private RateLimitDecision checkWindow(String key, Instant now, Duration window, int maxRequests, String message) {
        if (slidingWindows.size() >= MAX_BUCKETS && !slidingWindows.containsKey(key)) {
            pruneStaleWindows(now);
            if (slidingWindows.size() >= MAX_BUCKETS) {
                evictOldest(slidingWindows, 500);
            }
        }
        SlidingWindow bucket = slidingWindows.computeIfAbsent(key, k -> new SlidingWindow());
        RateLimitResult result = bucket.tryAcquire(now, window, maxRequests);
        if (!result.allowed()) {
            return RateLimitDecision.deny(result.retryAfterSeconds(), message, maxRequests);
        }
        return RateLimitDecision.allow(maxRequests, result.remaining());
    }

    private static boolean isAccountCreationPath(String path) {
        return "/api/users".equals(path) || "/api/students".equals(path) || "/api/teachers".equals(path);
    }

    private static boolean isSensitiveAuthMutation(String path) {
        return "/api/auth/forgot-password".equals(path)
            || "/api/auth/reset-password".equals(path)
            || "/api/institutions/requests".equals(path);
    }

    private static String stripQuery(String target) {
        if (target == null) {
            return "";
        }
        int q = target.indexOf('?');
        return q >= 0 ? target.substring(0, q) : target;
    }

    private void maybePrune(Instant now) {
        if ((opsCounter.incrementAndGet() & 0xFF) == 0) {
            pruneExpiredCooldowns(now);
            pruneStaleWindows(now);
        }
    }

    private void pruneExpiredCooldowns(Instant now) {
        cooldownTimestamps.entrySet().removeIf(entry -> !entry.getValue().isAfter(now));
    }

    private void pruneStaleWindows(Instant now) {
        Instant cutoff = now.minusSeconds(120);
        slidingWindows.entrySet().removeIf(entry -> entry.getValue().isStale(cutoff));
    }

    private static <K, V> void evictOldest(Map<K, V> map, int count) {
        Iterator<Map.Entry<K, V>> it = map.entrySet().iterator();
        int removed = 0;
        while (it.hasNext() && removed < count) {
            it.next();
            it.remove();
            removed++;
        }
    }
}
