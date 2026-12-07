package com.duolinfo.ia.proj.service;

import java.security.PublicKey;
import java.time.Duration;
import java.time.Instant;
import java.util.Iterator;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.springframework.stereotype.Service;

/**
 * Registro limitado em memória das chaves públicas de clientes que realizaram handshake
 * e cache anti-replay de nonces (previne reuso de comprovantes e ataques de repetição).
 */
@Service
public class ClientSecurityRegistryService {

    private static final int MAX_REGISTERED_CLIENTS = 50_000;
    private static final int MAX_NONCES = 100_000;
    private static final Duration KEY_REGISTRATION_TTL = Duration.ofMinutes(30);
    private static final Duration NONCE_TTL = Duration.ofMinutes(5);

    private final ConcurrentHashMap<String, RegisteredClient> clients = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Instant> usedNonces = new ConcurrentHashMap<>();
    private final AtomicInteger opsCounter = new AtomicInteger();

    public record RegisteredClient(
        String clientKeyId,
        PublicKey encryptionPublicKey,
        PublicKey signingPublicKey,
        String clientIp,
        Instant expiresAt
    ) {
        public boolean isExpired(Instant now) {
            return expiresAt.isBefore(now);
        }
    }

    public void registerClient(
            String clientKeyId,
            PublicKey encryptionPublicKey,
            PublicKey signingPublicKey,
            String clientIp) {
        Instant now = Instant.now();
        maybePrune(now);
        if (clients.size() >= MAX_REGISTERED_CLIENTS && !clients.containsKey(clientKeyId)) {
            pruneExpiredClients(now);
            if (clients.size() >= MAX_REGISTERED_CLIENTS) {
                evictOldestClient();
            }
        }
        clients.put(
            clientKeyId,
            new RegisteredClient(
                clientKeyId,
                encryptionPublicKey,
                signingPublicKey,
                clientIp,
                now.plus(KEY_REGISTRATION_TTL)
            )
        );
    }

    public Optional<RegisteredClient> findClient(String clientKeyId) {
        if (clientKeyId == null || clientKeyId.isBlank()) {
            return Optional.empty();
        }
        RegisteredClient client = clients.get(clientKeyId);
        if (client == null) {
            return Optional.empty();
        }
        Instant now = Instant.now();
        if (client.isExpired(now)) {
            clients.remove(clientKeyId, client);
            return Optional.empty();
        }
        return Optional.of(client);
    }

    /**
     * Registra o nonce caso nunca tenha sido usado; retorna {@code false} se for replay.
     */
    public boolean consumeNonce(String scope, String nonce) {
        if (scope == null || scope.isBlank() || nonce == null || nonce.isBlank()) {
            return false;
        }
        Instant now = Instant.now();
        maybePrune(now);
        if (usedNonces.size() >= MAX_NONCES) {
            pruneExpiredNonces(now);
            if (usedNonces.size() >= MAX_NONCES) {
                evictOldestNonce();
            }
        }
        String composite = scope + ":" + nonce;
        Instant expiresAt = now.plus(NONCE_TTL);
        Instant previous = usedNonces.putIfAbsent(composite, expiresAt);
        if (previous == null) {
            return true;
        }
        if (previous.isBefore(now)) {
            return usedNonces.replace(composite, previous, expiresAt);
        }
        return false;
    }

    public void clearAll() {
        clients.clear();
        usedNonces.clear();
    }

    private void maybePrune(Instant now) {
        if ((opsCounter.incrementAndGet() & 0xFF) == 0) {
            pruneExpiredClients(now);
            pruneExpiredNonces(now);
        }
    }

    private void pruneExpiredClients(Instant now) {
        clients.entrySet().removeIf(entry -> entry.getValue().isExpired(now));
    }

    private void pruneExpiredNonces(Instant now) {
        usedNonces.entrySet().removeIf(entry -> entry.getValue().isBefore(now));
    }

    private void evictOldestClient() {
        Iterator<Map.Entry<String, RegisteredClient>> it = clients.entrySet().iterator();
        int removed = 0;
        while (it.hasNext() && removed < 100) {
            it.next();
            it.remove();
            removed++;
        }
    }

    private void evictOldestNonce() {
        Iterator<Map.Entry<String, Instant>> it = usedNonces.entrySet().iterator();
        int removed = 0;
        while (it.hasNext() && removed < 500) {
            it.next();
            it.remove();
            removed++;
        }
    }
}
