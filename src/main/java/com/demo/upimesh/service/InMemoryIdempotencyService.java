package com.demo.upimesh.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Single-JVM idempotency cache. ConcurrentHashMap.putIfAbsent is the local
 * equivalent of Redis SET NX. Only correct while there is one server instance.
 */
@Service
@ConditionalOnProperty(name = "upi.mesh.store", havingValue = "memory", matchIfMissing = true)
public class InMemoryIdempotencyService implements IdempotencyService {

    private final Map<String, Instant> seen = new ConcurrentHashMap<>();
    private final long ttlSeconds;

    public InMemoryIdempotencyService(@Value("${upi.mesh.idempotency-ttl-seconds:86400}") long ttlSeconds) {
        this.ttlSeconds = ttlSeconds;
    }

    @Override
    public boolean claim(String packetHash) {
        return seen.putIfAbsent(packetHash, Instant.now()) == null;
    }

    @Override
    public void release(String packetHash) {
        seen.remove(packetHash);
    }

    @Override
    public long size() {
        return seen.size();
    }

    @Override
    public void clear() {
        seen.clear();
    }

    /** Periodically evict entries past their TTL so the map doesn't grow forever. */
    @Scheduled(fixedDelay = 60_000)
    public void evictExpired() {
        Instant cutoff = Instant.now().minusSeconds(ttlSeconds);
        seen.entrySet().removeIf(e -> e.getValue().isBefore(cutoff));
    }
}
