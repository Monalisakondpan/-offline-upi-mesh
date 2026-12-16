package com.demo.upimesh.notify;

import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.messaging.converter.MappingJackson2MessageConverter;
import org.springframework.messaging.simp.stomp.StompHeaders;
import org.springframework.messaging.simp.stomp.StompSession;
import org.springframework.messaging.simp.stomp.StompSessionHandlerAdapter;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.messaging.WebSocketStompClient;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The cross-service contract, end to end on a real RabbitMQ: a message exactly
 * as payment-service publishes it (its class name in __TypeId__, its JSON) to
 * the upi.events fanout reaches the receiver's browser over WebSocket.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.rabbitmq.listener.simple.auto-startup=true")
@ActiveProfiles("test")
@Testcontainers
@DirtiesContext
class RabbitEventsIntegrationTest {

    @Container
    @ServiceConnection
    static final RabbitMQContainer RABBIT = new RabbitMQContainer("rabbitmq:4.1-management-alpine");

    @LocalServerPort private int port;
    @Autowired private RabbitTemplate rabbit;
    @MockitoBean private RevokedTokens revoked;

    @Test
    void eventPublishedByPaymentServiceReachesTheBrowser() throws Exception {
        WebSocketStompClient client = new WebSocketStompClient(new StandardWebSocketClient());
        MappingJackson2MessageConverter converter = new MappingJackson2MessageConverter();
        converter.getObjectMapper().findAndRegisterModules();
        client.setMessageConverter(converter);
        StompHeaders headers = new StompHeaders();
        headers.add("Authorization", TestTokens.user("bob"));
        StompSession bob = client.connectAsync("ws://localhost:" + port + "/ws", (WebSocketHttpHeaders) null,
                headers, new StompSessionHandlerAdapter() {}).get(5, TimeUnit.SECONDS);
        BlockingQueue<PaymentEvent> inbox = WebSocketTest.subscribe(bob, "/user/queue/payments");

        String json = """
                {"transactionId":77,"status":"REJECTED","reason":"insufficient_funds",
                 "senderVpa":"dave@demo","receiverVpa":"bob@demo","amount":1000.00,
                 "completedAt":"2026-12-16T10:00:00Z","processingMillis":41}""";
        MessageProperties props = new MessageProperties();
        props.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        props.setHeader("__TypeId__", "com.demo.upimesh.events.PaymentEvent");   // payment-service's class
        rabbit.send(RabbitConfig.EVENTS_EXCHANGE, "",
                MessageBuilder.withBody(json.getBytes(StandardCharsets.UTF_8)).andProperties(props).build());

        PaymentEvent got = inbox.poll(10, TimeUnit.SECONDS);
        assertNotNull(got, "the receiver's browser got the event");
        assertEquals(77, got.transactionId());
        assertEquals("REJECTED", got.status());
        assertEquals("insufficient_funds", got.reason());
        bob.disconnect();
    }
}
