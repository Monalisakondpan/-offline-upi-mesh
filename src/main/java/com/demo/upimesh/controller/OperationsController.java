package com.demo.upimesh.controller;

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

    public OperationsController(ReconciliationService reconciliation, OutboxRepository outbox,
                                BridgeIngestionService bridge, ObjectProvider<AmqpAdmin> amqpAdmin) {
        this.reconciliation = reconciliation;
        this.outbox = outbox;
        this.bridge = bridge;
        this.amqpAdmin = amqpAdmin;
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
