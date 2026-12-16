package com.demo.upimesh.security.ratelimit;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Token bucket stored in Redis and updated by one Lua script.
 *
 * Why a script: "read tokens, refill, take one, write back" must happen as a
 * single step. Redis runs a script atomically, so two server instances can
 * never both spend the last token. The script also reads the clock from Redis
 * (TIME), so instances with slightly different clocks still agree.
 *
 * Each bucket is one small hash {tokens, ts} that expires on its own when idle.
 */
@Component
@ConditionalOnProperty(name = "upi.mesh.store", havingValue = "redis")
public class RedisRateLimiter implements RateLimiter {

    static final String PREFIX = "upi:rl:";

    private static final RedisScript<List> TOKEN_BUCKET = new DefaultRedisScript<>("""
            local capacity = tonumber(ARGV[1])
            local rate     = tonumber(ARGV[2])          -- tokens per millisecond
            local ttl_ms   = tonumber(ARGV[3])
            local t        = redis.call('TIME')          -- {seconds, microseconds}
            local now      = t[1] * 1000 + math.floor(t[2] / 1000)

            local state  = redis.call('HMGET', KEYS[1], 'tokens', 'ts')
            local tokens = tonumber(state[1])
            local ts     = tonumber(state[2])
            if tokens == nil then
              tokens = capacity
              ts = now
            end

            tokens = math.min(capacity, tokens + math.max(0, now - ts) * rate)
            local allowed = 0
            local retry_ms = 0
            if tokens >= 1 then
              tokens = tokens - 1
              allowed = 1
            else
              retry_ms = math.ceil((1 - tokens) / rate)
            end

            redis.call('HSET', KEYS[1], 'tokens', tostring(tokens), 'ts', now)
            redis.call('PEXPIRE', KEYS[1], ttl_ms)
            return {allowed, math.floor(tokens), retry_ms}
            """, List.class);

    private final StringRedisTemplate redis;

    public RedisRateLimiter(StringRedisTemplate redis) {
        this.redis = redis;
    }

    @Override
    public Decision tryConsume(String key, Limit limit) {
        List<?> result = redis.execute(TOKEN_BUCKET, List.of(PREFIX + key),
                String.valueOf(limit.capacity()),
                String.valueOf(limit.tokensPerMilli()),
                String.valueOf(limit.period().toMillis() * 2));
        if (result == null || result.size() != 3) {
            throw new IllegalStateException("Unexpected rate-limit script result: " + result);
        }
        return new Decision(
                ((Number) result.get(0)).longValue() == 1,
                ((Number) result.get(1)).longValue(),
                ((Number) result.get(2)).longValue());
    }
}
