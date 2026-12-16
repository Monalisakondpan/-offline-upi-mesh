package com.demo.upimesh.security.ratelimit;

import com.demo.upimesh.observability.PaymentMetrics;
import com.demo.upimesh.security.ratelimit.RateLimiter.Decision;
import com.demo.upimesh.security.ratelimit.RateLimiter.Limit;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Applies per-endpoint rate limits. Runs after JWT authentication, so
 * logged-in callers are limited per user and anonymous ones per IP address.
 *
 * | Endpoint                  | Key           | Why                                |
 * |---------------------------|---------------|------------------------------------|
 * | POST /api/auth/login      | client IP     | slows down password guessing       |
 * | POST /api/bridge/ingest   | user (bridge) | one bridge cannot flood the server |
 * | any other /api/**         | user or IP    | general abuse protection           |
 *
 * If Redis is unreachable the request is allowed (fail open) and a warning is
 * logged: an outage of the limiter should not take payments down with it.
 *
 * Client IP is request.getRemoteAddr(). Behind the gateway, Tomcat replaces it
 * with the client address from X-Forwarded-For, but only when the request
 * comes from a private network address (server.forward-headers-strategy=native),
 * so a caller on the internet cannot pick their own rate-limit bucket.
 * The gateway adds a coarse per-IP limit of its own in front (gateway/nginx.conf).
 */
public class RateLimitFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(RateLimitFilter.class);

    private final RateLimiter limiter;
    private final RateLimitProperties props;
    private final PaymentMetrics metrics;

    public RateLimitFilter(RateLimiter limiter, RateLimitProperties props, PaymentMetrics metrics) {
        this.limiter = limiter;
        this.props = props;
        this.metrics = metrics;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith("/api/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        String path = request.getRequestURI();
        boolean post = HttpMethod.POST.matches(request.getMethod());
        String user = authenticatedUser();
        String caller = user != null ? "user:" + user : "ip:" + request.getRemoteAddr();

        String bucket;
        Limit limit;
        if (post && path.equals("/api/auth/login")) {
            bucket = "login:ip:" + request.getRemoteAddr();
            limit = Limit.perMinute(props.loginPerMinute());
        } else if (post && path.equals("/api/bridge/ingest")) {
            bucket = "ingest:" + caller;
            limit = Limit.perMinute(props.ingestPerMinute());
        } else {
            bucket = "api:" + caller;
            limit = Limit.perMinute(props.apiPerMinute());
        }

        Decision decision;
        try {
            decision = limiter.tryConsume(bucket, limit);
        } catch (RuntimeException e) {
            log.warn("Rate limiter unavailable ({}); allowing request to {}", e.getMessage(), path);
            chain.doFilter(request, response);
            return;
        }

        response.setHeader("X-RateLimit-Limit", String.valueOf(limit.capacity()));
        response.setHeader("X-RateLimit-Remaining", String.valueOf(decision.remaining()));
        if (decision.allowed()) {
            chain.doFilter(request, response);
            return;
        }

        long retryAfterSeconds = Math.max(1, (decision.retryAfterMillis() + 999) / 1000);
        log.warn("Rate limit hit: bucket={} path={}", bucket, path);
        metrics.rateLimited(bucket.substring(0, bucket.indexOf(':')));
        response.setStatus(429);
        response.setHeader("Retry-After", String.valueOf(retryAfterSeconds));
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.getWriter().write("{\"error\":\"rate_limited\",\"message\":\"Too many requests. Try again in "
                + retryAfterSeconds + " s.\",\"retryAfterSeconds\":" + retryAfterSeconds + "}");
    }

    private static String authenticatedUser() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || auth instanceof AnonymousAuthenticationToken) {
            return null;
        }
        return auth.getName();
    }
}
