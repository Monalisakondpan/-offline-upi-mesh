package com.demo.upimesh.security;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * @param jwtSecret      HMAC-SHA256 signing key, at least 32 bytes. Set JWT_SECRET
 *                       outside development; anyone who knows it can mint tokens.
 * @param jwtTtl         lifetime of an access token
 * @param maxPinAttempts wrong UPI PINs in a row before the PIN is locked
 */
@ConfigurationProperties(prefix = "upi.security")
public record SecurityProperties(
        String jwtSecret,
        @DefaultValue("60m") Duration jwtTtl,
        @DefaultValue("3") int maxPinAttempts) {

    static final String ISSUER = "upi-offline-mesh";
}
