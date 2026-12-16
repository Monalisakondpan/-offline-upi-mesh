package com.demo.upimesh.queue;

import com.demo.upimesh.model.OutboxRepository;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Instant;

/**
 * Hands an outbox entry to RabbitMQ and marks it published only after the broker
 * CONFIRMS it has stored the message (publisher confirms). If RabbitMQ is down or
 * never confirms, the row stays unpublished and {@link OutboxRelayJob} retries.
 */
@Component
@ConditionalOnProperty(name = "upi.ingest.mode", havingValue = "async", matchIfMissing = true)
public class SettlementPublisher {

    private static final long CONFIRM_TIMEOUT_MS = 5_000;

    private final RabbitTemplate rabbit;
    private final OutboxRepository outbox;

    public SettlementPublisher(RabbitTemplate rabbit, OutboxRepository outbox) {
        this.rabbit = rabbit;
        this.outbox = outbox;
    }

    /** @throws org.springframework.amqp.AmqpException if not confirmed (caller decides what to do) */
    public void publish(long transactionId) {
        rabbit.invoke(channel -> {
            channel.convertAndSend(QueueConfig.SETTLEMENT_EXCHANGE, QueueConfig.SETTLEMENT_ROUTING_KEY,
                    new SettlementMessage(transactionId), message -> {
                        message.getMessageProperties().setMessageId("tx-" + transactionId);
                        return message;
                    });
            channel.waitForConfirmsOrDie(CONFIRM_TIMEOUT_MS);
            return null;
        });
        outbox.markPublished(transactionId, Instant.now());
    }
}
