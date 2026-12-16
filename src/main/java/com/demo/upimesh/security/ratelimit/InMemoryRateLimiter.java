package com.demo.upimesh.security.ratelimit;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Same token-bucket algorithm as the Redis Lua script, for a single JVM (tests). */
@Component
@ConditionalOnProperty(name = "upi.mesh.store", havingValue = "memory", matchIfMissing = true)
public class InMemoryRateLimiter implements RateLimiter {

    private static final class Bucket {
        double tokens;
        long lastRefillMillis;
    }

    private final Map<String, Bucket> buckets = new ConcurrentHashMap<>();

    @Override
    public Decision tryConsume(String key, Limit limit) {
        Bucket bucket = buckets.computeIfAbsent(key, k -> {
            Bucket b = new Bucket();
            b.tokens = limit.capacity();
            b.lastRefillMillis = System.currentTimeMillis();
            return b;
        });
        synchronized (bucket) {
            long now = System.currentTimeMillis();
            double rate = limit.tokensPerMilli();
            bucket.tokens = Math.min(limit.capacity(),
                    bucket.tokens + Math.max(0, now - bucket.lastRefillMillis) * rate);
            bucket.lastRefillMillis = now;
            if (bucket.tokens >= 1) {
                bucket.tokens -= 1;
                return new Decision(true, (long) bucket.tokens, 0);
            }
            return new Decision(false, 0, (long) Math.ceil((1 - bucket.tokens) / rate));
        }
    }
}
