package com.demo.upimesh.websocket;

import org.springframework.context.annotation.Configuration;
import org.springframework.messaging.simp.config.ChannelRegistration;
import org.springframework.messaging.simp.config.MessageBrokerRegistry;
import org.springframework.web.socket.config.annotation.EnableWebSocketMessageBroker;
import org.springframework.web.socket.config.annotation.StompEndpointRegistry;
import org.springframework.web.socket.config.annotation.WebSocketMessageBrokerConfigurer;

/**
 * Live dashboard updates: STOMP over a plain WebSocket at /ws.
 *
 * The browser opens one connection, authenticates with its JWT in the STOMP
 * CONNECT frame (browsers cannot set headers on the WebSocket handshake), and
 * subscribes to:
 *   /user/queue/payments   my payments (Spring routes it to this user's sessions only)
 *   /topic/ledger          every payment (ADMIN only)
 *
 * The in-memory broker only knows this instance's connections. Events reach
 * every instance through RabbitMQ (see PaymentEventPublisher), so it still
 * works behind a load balancer. Same-origin only (the default).
 */
@Configuration
@EnableWebSocketMessageBroker
public class WebSocketConfig implements WebSocketMessageBrokerConfigurer {

    private final StompAuthInterceptor auth;

    public WebSocketConfig(StompAuthInterceptor auth) {
        this.auth = auth;
    }

    @Override
    public void registerStompEndpoints(StompEndpointRegistry registry) {
        registry.addEndpoint("/ws");
    }

    @Override
    public void configureMessageBroker(MessageBrokerRegistry registry) {
        registry.enableSimpleBroker("/topic", "/queue");
        registry.setApplicationDestinationPrefixes("/app");
        registry.setUserDestinationPrefix("/user");
    }

    @Override
    public void configureClientInboundChannel(ChannelRegistration registration) {
        registration.interceptors(auth);
    }
}
