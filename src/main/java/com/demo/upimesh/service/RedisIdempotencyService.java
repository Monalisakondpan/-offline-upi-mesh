package com.demo.upimesh.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;

/**
 * Idempotency claims in Redis, shared by every server instance.
 *
 *   claim   = SET upi:idem:{hash} {timestamp} NX EX {ttl}
 *   release = DEL upi:idem:{hash}
 *
 * SET ... NX is atomic inside Redis, so even with several backend replicas
 * behind a load balancer, exactly one of them wins a given packet. The EX
 * expiry means old hashes clean themselves up; no scheduled job is needed.
 */
@Service
@ConditionalOnProperty(name = "upi.mesh.store", havingValue = "redis")
public class RedisIdempotencyService implements IdempotencyService {

    static final String PREFIX = "upi:idem:";

    private final StringRedisTemplate redis;
    private final Duration ttl;

    public RedisIdempotencyService(StringRedisTemplate redis,
                                   @Value("${upi.mesh.idempotency-ttl-seconds:86400}") long ttlSeconds) {
        this.redis = redis;
        this.ttl = Duration.ofSeconds(ttlSeconds);
    }

    @Override
    public boolean claim(String packetHash) {
        Boolean claimed = redis.opsForValue()
                .setIfAbsent(PREFIX + packetHash, Instant.now().toString(), ttl);
        return Boolean.TRUE.equals(claimed);
    }

    @Override
    public void release(String packetHash) {
        redis.delete(PREFIX + packetHash);
    }

    @Override
    public long size() {
        return RedisKeys.count(redis, PREFIX + "*");
    }

    @Override
    public void clear() {
        RedisKeys.deleteAll(redis, PREFIX + "*");
    }
}
