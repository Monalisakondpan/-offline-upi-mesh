package com.demo.upimesh;

import com.demo.upimesh.jobs.OutboxRelayJob;
import com.demo.upimesh.model.AccountRepository;
import com.demo.upimesh.model.MeshPacket;
import com.demo.upimesh.model.OutboxRepository;
import com.demo.upimesh.model.TransactionStatus;
import com.demo.upimesh.queue.QueueConfig;
import com.demo.upimesh.queue.SettlementMessage;
import com.demo.upimesh.service.BridgeIngestionService;
import com.demo.upimesh.service.BridgeIngestionService.IngestResult;
import com.demo.upimesh.service.BridgeIngestionService.Outcome;
import com.demo.upimesh.service.DemoService;
import com.demo.upimesh.service.IdempotencyService;
import com.demo.upimesh.service.LedgerService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Queue mode against a real RabbitMQ 4: accept fast, settle in the background,
 * dead-letter poison messages, survive a broker outage via the outbox.
 * Skipped automatically when Docker is not running.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(properties = {
        "upi.ingest.mode=async",
        "spring.rabbitmq.listener.simple.auto-startup=true",
        "spring.rabbitmq.listener.simple.retry.initial-interval=50ms"})
@ActiveProfiles("test")
@DirtiesContext // close the context (and its listeners) when the broker container stops
class RabbitIntegrationTest {

    @Container
    @ServiceConnection
    static final RabbitMQContainer RABBIT = new RabbitMQContainer(DockerImageName.parse("rabbitmq:4.2-management-alpine"));

    @Autowired private BridgeIngestionService bridge;
    @Autowired private DemoService demo;
    @Autowired private LedgerService ledger;
    @Autowired private AccountRepository accounts;
    @Autowired private OutboxRepository outbox;
    @Autowired private OutboxRelayJob relay;
    @Autowired private IdempotencyService idempotency;
    @Autowired private RabbitTemplate rabbit;
    @Autowired private AmqpAdmin admin;
    @Autowired private JdbcTemplate jdbc;

    @BeforeEach
    void clear() {
        idempotency.clear();
    }

    @Test
    void uploadIsAcceptedThenSettledByTheWorker() throws Exception {
        BigDecimal carolBefore = balance("carol@demo");
        MeshPacket p = demo.createPacket("alice@demo", "carol@demo", new BigDecimal("15.00"), "1234", 5);

        IngestResult r = bridge.ingest(p, "rabbit-bridge", 2);

        assertEquals(Outcome.ACCEPTED, r.outcome());
        assertNotNull(r.transactionId());
        awaitStatus(r.transactionId(), TransactionStatus.SETTLED);
        assertEquals(0, carolBefore.add(new BigDecimal("15.00")).compareTo(balance("carol@demo")));

        // Duplicate upload of the same packet: dropped at the door, nothing queued.
        assertEquals(Outcome.DUPLICATE_DROPPED, bridge.ingest(p, "rabbit-bridge-2", 3).outcome());
    }

    @Test
    void tamperedPacketIsAcceptedThenFailedInTheBackground() throws Exception {
        MeshPacket p = demo.createPacket("alice@demo", "bob@demo", new BigDecimal("1.00"), "1234", 5);
        char[] c = p.getCiphertext().toCharArray();
        c[c.length / 2] = c[c.length / 2] == 'A' ? 'B' : 'A';
        p.setCiphertext(new String(c));

        IngestResult r = bridge.ingest(p, "evil-bridge", 1);

        assertEquals(Outcome.ACCEPTED, r.outcome(), "the bridge cannot tell; the worker can");
        awaitStatus(r.transactionId(), TransactionStatus.FAILED);
        assertEquals("decryption_failed", ledger.find(r.transactionId()).orElseThrow().failureReason());
    }

    @Test
    void burstOfUploadsAllSettle() throws Exception {
        List<Long> ids = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            String from = i % 2 == 0 ? "alice@demo" : "bob@demo";
            String to = i % 2 == 0 ? "bob@demo" : "alice@demo";
            ids.add(bridge.ingest(demo.createPacket(from, to, new BigDecimal("1.00"), "1234", 5), "burst", 1)
                    .transactionId());
        }
        for (Long id : ids) {
            awaitStatus(id, TransactionStatus.SETTLED);
        }
    }

    @Test
    void poisonMessageEndsUpInTheDeadLetterQueue() {
        int before = dlqDepth();
        rabbit.convertAndSend(QueueConfig.SETTLEMENT_EXCHANGE, QueueConfig.SETTLEMENT_ROUTING_KEY,
                new SettlementMessage(987_654_321L));
        await().atMost(Duration.ofSeconds(15)).until(() -> dlqDepth() == before + 1);
    }

    /**
     * The transactional outbox: the payment is recorded, but the immediate
     * publish "failed" (simulated by clearing published_at). The relay job
     * finds it and the payment still settles.
     */
    @Test
    void relayJobPublishesWhatTheImmediatePublishMissed() throws Exception {
        rabbitListenersPaused(() -> {
            MeshPacket p = demo.createPacket("dave@demo", "carol@demo", new BigDecimal("2.00"), "1234", 5);
            long txId = bridge.ingest(p, "flaky-bridge", 1).transactionId();
            // Pretend the publish after commit never happened
            jdbc.update("update settlement_outbox set published_at = null, publish_count = 0, "
                    + "created_at = created_at - interval '10' second where transaction_id = ?", txId);
            purgeSettlementQueue();
            return txId;
        });
        long txId = jdbc.queryForObject(
                "select transaction_id from settlement_outbox where published_at is null", Long.class);

        relay.relay();

        awaitStatus(txId, TransactionStatus.SETTLED);
        relay.cleanup();
        assertFalse(outbox.existsById(txId), "ciphertext deleted once the payment is final");
    }

    // ------------------------------------------------------------------ helpers

    private interface Step { long run() throws Exception; }

    @Autowired private org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry listeners;

    private void rabbitListenersPaused(Step step) throws Exception {
        listeners.stop();
        try {
            step.run();
        } finally {
            listeners.start();
        }
    }

    private void purgeSettlementQueue() {
        admin.purgeQueue(QueueConfig.SETTLEMENT_QUEUE, false);
    }

    private int dlqDepth() {
        var info = admin.getQueueInfo(QueueConfig.DEAD_LETTER_QUEUE);
        return info == null ? 0 : info.getMessageCount();
    }

    private void awaitStatus(long txId, TransactionStatus expected) {
        await().atMost(Duration.ofSeconds(20)).pollInterval(Duration.ofMillis(100))
                .until(() -> ledger.find(txId).orElseThrow().status() == expected);
    }

    private BigDecimal balance(String vpa) {
        return accounts.findById(vpa).orElseThrow().getBalance();
    }
}
