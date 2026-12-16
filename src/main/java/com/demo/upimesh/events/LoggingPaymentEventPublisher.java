package com.demo.upimesh.events;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Sync mode (tests, running without RabbitMQ): there is no broker to carry the
 * event to notification-service, so it is only logged. Live updates need the
 * queue mode.
 */
@Component
@ConditionalOnProperty(name = "upi.ingest.mode", havingValue = "sync")
public class LoggingPaymentEventPublisher implements PaymentEventPublisher {

    private static final Logger log = LoggerFactory.getLogger(LoggingPaymentEventPublisher.class);

    @Override
    public void publish(PaymentEvent event) {
        log.debug("Payment {} finished: {}", event.transactionId(), event.status());
    }
}
