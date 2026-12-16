package com.demo.upimesh;

import com.demo.upimesh.events.PaymentEvent;
import com.demo.upimesh.model.TransactionStatus;
import com.demo.upimesh.security.JwtService;
import com.demo.upimesh.service.BridgeIngestionService;
import com.demo.upimesh.service.DemoService;
import com.demo.upimesh.service.IdempotencyService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.messaging.converter.MappingJackson2MessageConverter;
import org.springframework.messaging.simp.stomp.*;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.messaging.WebSocketStompClient;

import java.lang.reflect.Type;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

/** Live updates: the right people get the right events, and nobody else. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class WebSocketTest {

    @LocalServerPort private int port;
    @Autowired private JwtService jwt;
    @Autowired private BridgeIngestionService bridge;
    @Autowired private DemoService demo;
    @Autowired private IdempotencyService idempotency;
    @Autowired private com.demo.upimesh.model.AppUserRepository users;

    private WebSocketStompClient client;
    private final List<StompSession> sessions = new ArrayList<>();

    @BeforeEach
    void setUp() {
        idempotency.clear();
        client = new WebSocketStompClient(new StandardWebSocketClient());
        MappingJackson2MessageConverter converter = new MappingJackson2MessageConverter();
        converter.getObjectMapper().findAndRegisterModules();
        client.setMessageConverter(converter);
    }

    @AfterEach
    void tearDown() {
        sessions.forEach(s -> { if (s.isConnected()) s.disconnect(); });
    }

    @Test
    void senderReceiverAndAdminAreNotifiedButOthersAreNot() throws Exception {
        BlockingQueue<PaymentEvent> bob = subscribe(connect("bob"), "/user/queue/payments");
        BlockingQueue<PaymentEvent> alice = subscribe(connect("alice"), "/user/queue/payments");
        BlockingQueue<PaymentEvent> dave = subscribe(connect("dave"), "/user/queue/payments");
        BlockingQueue<PaymentEvent> admin = subscribe(connect("admin"), "/topic/ledger");

        bridge.ingest(demo.createPacket("alice@demo", "bob@demo", new BigDecimal("9.00"), "1234", 5), "ws-bridge", 1);

        PaymentEvent toBob = bob.poll(5, TimeUnit.SECONDS);
        assertNotNull(toBob, "receiver is notified");
        assertEquals(TransactionStatus.SETTLED, toBob.status());
        assertEquals(0, new BigDecimal("9.00").compareTo(toBob.amount()));
        assertNotNull(alice.poll(5, TimeUnit.SECONDS), "sender is notified");
        assertNotNull(admin.poll(5, TimeUnit.SECONDS), "admin sees every payment");
        assertNull(dave.poll(500, TimeUnit.MILLISECONDS), "an unrelated user sees nothing");
    }

    @Test
    void connectWithoutTokenIsRefused() {
        CompletableFuture<StompSession> f = client.connectAsync(url(), new StompSessionHandlerAdapter() {});
        assertThrows(ExecutionException.class, () -> f.get(5, TimeUnit.SECONDS).subscribe("/user/queue/payments",
                new StompSessionHandlerAdapter() {}).getSubscriptionId());
    }

    @Test
    void userCannotSubscribeToTheAdminLedger() throws Exception {
        CompletableFuture<Throwable> error = new CompletableFuture<>();
        StompHeaders headers = new StompHeaders();
        headers.add("Authorization", "Bearer " + token("carol"));
        StompSession s = client.connectAsync(url(), (org.springframework.web.socket.WebSocketHttpHeaders) null, headers, new StompSessionHandlerAdapter() {
            @Override
            public void handleTransportError(StompSession session, Throwable exception) {
                error.complete(exception);
            }
            @Override
            public void handleException(StompSession session, StompCommand command, StompHeaders h, byte[] p, Throwable e) {
                error.complete(e);
            }
        }).get(5, TimeUnit.SECONDS);
        sessions.add(s);
        s.subscribe("/topic/ledger", new StompSessionHandlerAdapter() {});

        // The server answers a forbidden SUBSCRIBE with an ERROR frame and closes the session.
        assertNotNull(error.get(5, TimeUnit.SECONDS));
        assertFalse(s.isConnected());
    }

    // ------------------------------------------------------------------ helpers

    private String token(String username) {
        return jwt.issue(users.findByUsername(username).orElseThrow()).value();
    }

    private String url() {
        return "ws://localhost:" + port + "/ws";
    }

    private StompSession connect(String username) throws Exception {
        StompHeaders headers = new StompHeaders();
        headers.add("Authorization", "Bearer " + token(username));
        StompSession s = client.connectAsync(url(), (org.springframework.web.socket.WebSocketHttpHeaders) null, headers, new StompSessionHandlerAdapter() {})
                .get(5, TimeUnit.SECONDS);
        sessions.add(s);
        return s;
    }

    private BlockingQueue<PaymentEvent> subscribe(StompSession session, String destination) throws Exception {
        BlockingQueue<PaymentEvent> received = new LinkedBlockingQueue<>();
        session.subscribe(destination, new StompFrameHandler() {
            @Override
            public Type getPayloadType(StompHeaders headers) {
                return PaymentEvent.class;
            }
            @Override
            public void handleFrame(StompHeaders headers, Object payload) {
                received.add((PaymentEvent) payload);
            }
        });
        Thread.sleep(200); // let the SUBSCRIBE reach the broker before anything is published
        return received;
    }
}
