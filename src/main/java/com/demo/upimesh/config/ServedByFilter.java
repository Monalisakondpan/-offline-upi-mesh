package com.demo.upimesh.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Load-balancing made visible:
 *   X-Served-By   which replica answered (container / pod hostname)
 *   X-Request-ID  the id the gateway gave this request, echoed back and put in
 *                 every log line written while handling it ("requestId" in the
 *                 JSON logs), so one request can be followed across services.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class ServedByFilter extends OncePerRequestFilter {

    private final String instance;

    public ServedByFilter(@Value("${upi.instance-id:${HOSTNAME:local}}") String instance) {
        this.instance = instance;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        response.setHeader("X-Served-By", instance);
        String requestId = request.getHeader("X-Request-ID");
        if (requestId != null && requestId.matches("[A-Za-z0-9-]{1,64}")) {
            response.setHeader("X-Request-ID", requestId);
            MDC.put("requestId", requestId);
        }
        try {
            chain.doFilter(request, response);
        } finally {
            MDC.remove("requestId");
        }
    }
}
