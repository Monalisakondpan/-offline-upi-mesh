package com.demo.upimesh.queue;

import com.demo.upimesh.service.BridgeIngestionService;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Consumes settlement messages: decrypt, validate, check freshness, settle.
 *
 * Delivery is at-least-once, so the same message can arrive twice (a worker
 * crashed before acknowledging, or the relay re-sent a stuck payment). That is
 * safe: settlement locks the transaction row and skips finished payments.
 *
 * An exception = "not done": Spring retries 3 times with back-off
 * (spring.rabbitmq.listener.simple.retry.*), then rejects the message and
 * RabbitMQ moves it to the dead-letter queue.
 */
@Component
@ConditionalOnProperty(name = "upi.ingest.mode", havingValue = "async", matchIfMissing = true)
public class SettlementWorker {

    private final BridgeIngestionService pipeline;

    public SettlementWorker(BridgeIngestionService pipeline) {
        this.pipeline = pipeline;
    }

    @RabbitListener(queues = QueueConfig.SETTLEMENT_QUEUE, concurrency = "${upi.queue.workers:4-8}")
    void onMessage(SettlementMessage message) {
        pipeline.processAccepted(message.transactionId());
    }
}
