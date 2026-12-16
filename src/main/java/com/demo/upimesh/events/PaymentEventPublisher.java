package com.demo.upimesh.events;

/**
 * Announces finished payments.
 *
 * Queue mode: {@link RabbitPaymentEventPublisher} sends the event to the
 * RabbitMQ fanout exchange {@code upi.events}. notification-service (a separate
 * service) consumes it and pushes it to browsers over WebSocket.
 * Sync mode (tests, no RabbitMQ): {@link LoggingPaymentEventPublisher}.
 */
public interface PaymentEventPublisher {
    void publish(PaymentEvent event);
}
