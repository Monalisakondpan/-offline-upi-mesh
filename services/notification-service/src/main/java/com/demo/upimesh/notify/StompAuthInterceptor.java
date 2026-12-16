package com.demo.upimesh.notify;

import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.MessageDeliveryException;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.messaging.support.MessageHeaderAccessor;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Security for WebSocket messages (HTTP security does not see them):
 *
 * CONNECT    must carry "Authorization: Bearer <JWT>" issued by payment-service:
 *            signature, expiry, issuer, not revoked by logout.
 * SUBSCRIBE  /user/queue/payments: any logged-in user (Spring only ever delivers
 *            a user's own messages there); /topic/ledger: ADMIN only; nothing else.
 * SEND       refused: the server pushes, clients only listen.
 */
@Component
public class StompAuthInterceptor implements ChannelInterceptor {

    static final String USER_PAYMENTS = "/user" + LiveNotifier.USER_QUEUE;

    private final JwtDecoder jwtDecoder;

    public StompAuthInterceptor(JwtDecoder jwtDecoder) {
        this.jwtDecoder = jwtDecoder;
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

    /** The session is named by the VPA (admins have none: their username). */
    private Authentication authenticate(String header) {
        if (header == null || !header.startsWith("Bearer ")) {
            throw new MessageDeliveryException("Missing bearer token");
        }
        try {
            Jwt jwt = jwtDecoder.decode(header.substring(7));
            String vpa = jwt.getClaimAsString("vpa");
            String role = jwt.getClaimAsString("role");
            return new JwtAuthenticationToken(jwt, List.of(new SimpleGrantedAuthority("ROLE_" + role)),
                    vpa != null ? vpa : jwt.getSubject());
        } catch (JwtException e) {
            throw new MessageDeliveryException("Invalid or revoked token");
        }
    }

    private void authorizeSubscription(StompHeaderAccessor stomp) {
        Authentication user = (Authentication) stomp.getUser();
        if (user == null) {
            throw new MessageDeliveryException("Not connected");
        }
        String destination = stomp.getDestination();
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
