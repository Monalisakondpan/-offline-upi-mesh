package com.demo.upimesh.events;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** Single-JVM mode: hand the event straight to this instance's WebSocket clients. */
@Component
@ConditionalOnProperty(name = "upi.ingest.mode", havingValue = "sync")
public class LocalPaymentEventPublisher implements PaymentEventPublisher {

    private final LiveNotifier notifier;

    public LocalPaymentEventPublisher(LiveNotifier notifier) {
        this.notifier = notifier;
    }

    @Override
    public void publish(PaymentEvent event) {
        notifier.deliver(event);
    }
}
