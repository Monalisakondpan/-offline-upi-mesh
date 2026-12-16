package com.demo.upimesh.events;

import com.demo.upimesh.queue.QueueConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Queue mode: publish the event to the {@code upi.events} fanout exchange.
 * notification-service consumes it and pushes it to the right browsers over
 * WebSocket. This service no longer knows (or cares) who is listening.
 *
 * A lost notification is not a lost payment (the ledger is the truth, and the
 * dashboard re-reads it), so publishing is best-effort.
 */
@Component
@ConditionalOnProperty(name = "upi.ingest.mode", havingValue = "async", matchIfMissing = true)
public class RabbitPaymentEventPublisher implements PaymentEventPublisher {

    private static final Logger log = LoggerFactory.getLogger(RabbitPaymentEventPublisher.class);

    private final RabbitTemplate rabbit;

    public RabbitPaymentEventPublisher(RabbitTemplate rabbit) {
        this.rabbit = rabbit;
    }

    @Override
    public void publish(PaymentEvent event) {
        try {
            rabbit.convertAndSend(QueueConfig.EVENTS_EXCHANGE, "", event);
        } catch (AmqpException e) {
            log.warn("Could not broadcast event for tx {}: {}", event.transactionId(), e.getMessage());
        }
    }
}
