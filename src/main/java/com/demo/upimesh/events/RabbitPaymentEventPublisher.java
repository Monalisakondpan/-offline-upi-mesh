package com.demo.upimesh.events;

import com.demo.upimesh.queue.QueueConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Queue mode: fan the event out to all instances, and receive it on this one.
 * A lost notification is not a lost payment (the ledger is the truth, and the
 * dashboard re-reads it), so publishing is best-effort.
 */
@Component
@ConditionalOnProperty(name = "upi.ingest.mode", havingValue = "async", matchIfMissing = true)
public class RabbitPaymentEventPublisher implements PaymentEventPublisher {

    private static final Logger log = LoggerFactory.getLogger(RabbitPaymentEventPublisher.class);

    private final RabbitTemplate rabbit;
    private final LiveNotifier notifier;

    public RabbitPaymentEventPublisher(RabbitTemplate rabbit, LiveNotifier notifier) {
        this.rabbit = rabbit;
        this.notifier = notifier;
    }

    @Override
    public void publish(PaymentEvent event) {
        try {
            rabbit.convertAndSend(QueueConfig.EVENTS_EXCHANGE, "", event);
        } catch (AmqpException e) {
            log.warn("Could not broadcast event for tx {}: {}", event.transactionId(), e.getMessage());
        }
    }

    /** Each instance has its own temporary queue bound to the fanout exchange. */
    @RabbitListener(queues = "#{paymentEventsQueue.name}")
    void onEvent(PaymentEvent event) {
        notifier.deliver(event);
    }
}
