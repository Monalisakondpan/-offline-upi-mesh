package com.demo.upimesh.security.ratelimit;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** Requests per minute for each rate-limited group (see {@link RateLimitFilter}). */
@ConfigurationProperties(prefix = "upi.rate-limit")
public record RateLimitProperties(
        @DefaultValue("5") int loginPerMinute,
        @DefaultValue("60") int ingestPerMinute,
        @DefaultValue("300") int apiPerMinute) {
}
