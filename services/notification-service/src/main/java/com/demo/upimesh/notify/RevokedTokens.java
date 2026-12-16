package com.demo.upimesh.notify;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Logout writes the token id to Redis (payment-service, key upi:jwt:revoked:{jti}).
 * Every service checks the same key, so a logged-out token stops working everywhere.
 *
 * If Redis is unreachable the token is treated as valid (fail open): this
 * service only shows notifications, it cannot move money.
 */
@Component
public class RevokedTokens {

    private static final Logger log = LoggerFactory.getLogger(RevokedTokens.class);
    static final String PREFIX = "upi:jwt:revoked:";

    private final StringRedisTemplate redis;

    public RevokedTokens(StringRedisTemplate redis) {
        this.redis = redis;
    }

    public boolean isRevoked(String tokenId) {
        try {
            return Boolean.TRUE.equals(redis.hasKey(PREFIX + tokenId));
        } catch (RuntimeException e) {
            log.warn("Cannot reach Redis to check token revocation ({}); allowing", e.getMessage());
            return false;
        }
    }
}
