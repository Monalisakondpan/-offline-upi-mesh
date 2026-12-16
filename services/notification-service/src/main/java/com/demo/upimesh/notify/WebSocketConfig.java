package com.demo.upimesh.notify;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.EventListener;
import org.springframework.messaging.simp.config.ChannelRegistration;
import org.springframework.messaging.simp.config.MessageBrokerRegistry;
import org.springframework.web.socket.config.annotation.EnableWebSocketMessageBroker;
import org.springframework.web.socket.config.annotation.StompEndpointRegistry;
import org.springframework.web.socket.config.annotation.WebSocketMessageBrokerConfigurer;
import org.springframework.web.socket.messaging.SessionConnectedEvent;
import org.springframework.web.socket.messaging.SessionDisconnectEvent;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * STOMP over a plain WebSocket at /ws. The browser authenticates with its JWT
 * in the CONNECT frame (browsers cannot set headers on the handshake).
 *
 * The simple in-memory broker only knows this replica's connections; RabbitMQ
 * gives every replica every event, so any replica can serve any browser and
 * the gateway may balance new connections freely.
 */
@Configuration
@EnableWebSocketMessageBroker
public class WebSocketConfig implements WebSocketMessageBrokerConfigurer {

    private final StompAuthInterceptor auth;
    private final AtomicInteger connected = new AtomicInteger();

    public WebSocketConfig(StompAuthInterceptor auth, MeterRegistry registry) {
        this.auth = auth;
        Gauge.builder("upi.websocket.sessions", connected, AtomicInteger::get)
                .description("Browsers connected to this replica")
                .register(registry);
    }

    @Override
    public void registerStompEndpoints(StompEndpointRegistry registry) {
        // Same origin only (the default): the dashboard is served through the same gateway.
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

    @EventListener
    void onConnected(SessionConnectedEvent e) {
        connected.incrementAndGet();
    }

    @EventListener
    void onDisconnected(SessionDisconnectEvent e) {
        connected.updateAndGet(n -> Math.max(0, n - 1));
    }
}
