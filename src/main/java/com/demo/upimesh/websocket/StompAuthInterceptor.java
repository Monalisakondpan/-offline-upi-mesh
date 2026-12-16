package com.demo.upimesh.websocket;

import com.demo.upimesh.events.LiveNotifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.MessageDeliveryException;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.messaging.support.MessageHeaderAccessor;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.stereotype.Component;

/**
 * Security for WebSocket messages (HTTP security does not see them):
 *
 * CONNECT    must carry "Authorization: Bearer <JWT>"; the same checks as the
 *            REST API (signature, expiry, issuer, not revoked by logout).
 * SUBSCRIBE  /user/queue/payments: any logged-in user (Spring only ever
 *            delivers a user's own messages there); /topic/ledger: ADMIN only;
 *            anything else is refused.
 * SEND       refused: the server pushes, clients only listen.
 */
@Component
public class StompAuthInterceptor implements ChannelInterceptor {

    private static final Logger log = LoggerFactory.getLogger(StompAuthInterceptor.class);
    static final String USER_PAYMENTS = "/user" + LiveNotifier.USER_QUEUE;

    private final JwtDecoder jwtDecoder;
    private final JwtAuthenticationConverter converter;

    public StompAuthInterceptor(JwtDecoder jwtDecoder, JwtAuthenticationConverter converter) {
        this.jwtDecoder = jwtDecoder;
        this.converter = converter;
    }

    @Override
    public Message<?> preSend(Message<?> message, MessageChannel channel) {
        StompHeaderAccessor stomp = MessageHeaderAccessor.getAccessor(message, StompHeaderAccessor.class);
        if (stomp == null || stomp.getCommand() == null) {
            return message;
        }
        switch (stomp.getCommand()) {
            case CONNECT -> stomp.setUser(authenticate(stomp.getFirstNativeHeader("Authorization")));
            case SUBSCRIBE -> authorizeSubscription(stomp);
            case SEND -> throw new MessageDeliveryException("Clients may not send messages");
            default -> { }
        }
        return message;
    }

    private Authentication authenticate(String header) {
        if (header == null || !header.startsWith("Bearer ")) {
            throw new MessageDeliveryException("Missing bearer token");
        }
        try {
            AbstractAuthenticationToken auth = converter.convert(jwtDecoder.decode(header.substring(7)));
            log.debug("WebSocket connected: {}", auth.getName());
            return auth;
        } catch (JwtException e) {
            throw new MessageDeliveryException("Invalid or revoked token");
        }
    }

    private void authorizeSubscription(StompHeaderAccessor stomp) {
        Authentication user = (Authentication) stomp.getUser();
        String destination = stomp.getDestination();
        if (user == null) {
            throw new MessageDeliveryException("Not connected");
        }
        if (USER_PAYMENTS.equals(destination)) {
            return;
        }
        boolean admin = user.getAuthorities().stream().anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()));
        if (LiveNotifier.ADMIN_TOPIC.equals(destination) && admin) {
            return;
        }
        throw new MessageDeliveryException("Subscription to " + destination + " not allowed");
    }
}
