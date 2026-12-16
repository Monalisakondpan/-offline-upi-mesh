package com.demo.upimesh.security.ratelimit;

import java.time.Duration;

/**
 * Token-bucket rate limiter.
 *
 * Each key (for example "login:ip:203.0.113.7") owns a bucket holding at most
 * {@code capacity} tokens, refilled continuously at capacity / period. A
 * request takes one token; an empty bucket means HTTP 429. Short bursts are
 * fine, sustained floods are not.
 */
public interface RateLimiter {

    Decision tryConsume(String key, Limit limit);

    /** {@code capacity} requests per {@code period}. */
    record Limit(int capacity, Duration period) {
        public static Limit perMinute(int capacity) {
            return new Limit(capacity, Duration.ofMinutes(1));
        }

        double tokensPerMilli() {
            return (double) capacity / period.toMillis();
        }
    }

    /** @param retryAfterMillis how long until one token is available again (0 if allowed). */
    record Decision(boolean allowed, long remaining, long retryAfterMillis) {}
}
