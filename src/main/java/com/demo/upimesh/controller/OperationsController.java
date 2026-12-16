package com.demo.upimesh.controller;

import com.demo.upimesh.model.TransactionRepository;
import com.demo.upimesh.model.TransactionStatus;
import com.demo.upimesh.service.IdempotencyService;
import com.demo.upimesh.jobs.ReconciliationService;
import com.demo.upimesh.model.OutboxRepository;
import com.demo.upimesh.queue.QueueConfig;
import com.demo.upimesh.service.BridgeIngestionService;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.QueueInformation;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/** ADMIN only (SecurityConfig: /api/admin/**). Operational views for the demo. */
@RestController
@RequestMapping("/api/admin")
public class OperationsController {

    private final ReconciliationService reconciliation;
    private final OutboxRepository outbox;
    private final BridgeIngestionService bridge;
    private final ObjectProvider<AmqpAdmin> amqpAdmin;
    private final TransactionRepository transactions;
    private final IdempotencyService idempotency;

    public OperationsController(ReconciliationService reconciliation, OutboxRepository outbox,
                                BridgeIngestionService bridge, ObjectProvider<AmqpAdmin> amqpAdmin,
                                TransactionRepository transactions, IdempotencyService idempotency) {
        this.reconciliation = reconciliation;
        this.outbox = outbox;
        this.bridge = bridge;
        this.amqpAdmin = amqpAdmin;
        this.transactions = transactions;
        this.idempotency = idempotency;
    }

    /**
     * Payments per state, read from the database: the same answer whichever
     * replica serves the request (per-instance metrics are not). The load test
     * uses it to wait until every accepted payment has finished.
     */
    @GetMapping("/stats")
    public Map<String, Object> stats() {
        Map<String, Long> byStatus = new LinkedHashMap<>();
        for (TransactionStatus s : TransactionStatus.values()) {
            byStatus.put(s.name(), 0L);
        }
        for (Object[] row : transactions.countGroupedByStatus()) {
            byStatus.put(((TransactionStatus) row[0]).name(), (Long) row[1]);
        }
        long inFlight = byStatus.get("RECEIVED") + byStatus.get("DECRYPTED");
        return Map.of("byStatus", byStatus, "inFlight", inFlight,
                "total", byStatus.values().stream().mapToLong(Long::longValue).sum());
    }

    /**
     * Forget the fast duplicate-check cache (Redis). Called by mesh-simulator's
     * "reset" so a demo can be replayed. The database still refuses true
     * duplicates (unique packet hash), so this cannot cause double payments.
     */
    @PostMapping("/idempotency/clear")
    public Map<String, Object> clearIdempotencyCache() {
        long before = idempotency.size();
        idempotency.clear();
        return Map.of("cleared", before);
    }

    @GetMapping("/idempotency")
    public Map<String, Object> idempotencyCache() {
        return Map.of("size", idempotency.size());
    }

    /** Run the ledger reconciliation now instead of waiting for the schedule. */
    @PostMapping("/reconcile")
    public ReconciliationService.Report reconcile() {
        return reconciliation.run();
    }

    /** Queue depths, consumers and outbox backlog. */
    @GetMapping("/pipeline")
    public Map<String, Object> pipeline() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("mode", bridge.isAsync() ? "async (RabbitMQ)" : "sync");
        out.put("outboxUnpublished", outbox.countByPublishedAtIsNull());
        out.put("outboxEntries", outbox.count());
        if (bridge.isAsync()) {
            AmqpAdmin admin = amqpAdmin.getIfAvailable();
            if (admin != null) {
                out.put("settlementQueue", describe(admin.getQueueInfo(QueueConfig.SETTLEMENT_QUEUE)));
                out.put("deadLetterQueue", describe(admin.getQueueInfo(QueueConfig.DEAD_LETTER_QUEUE)));
            }
        }
        return out;
    }

    private static Map<String, Object> describe(QueueInformation q) {
        if (q == null) {
            return Map.of("available", false);
        }
        return Map.of("messages", q.getMessageCount(), "consumers", q.getConsumerCount());
    }
}
