package com.demo.upimesh.events;

/**
 * Announces finished payments.
 *
 * Queue mode: {@link RabbitPaymentEventPublisher} sends the event to a RabbitMQ
 * fanout exchange. EVERY app instance receives it and pushes it to the browsers
 * connected to that instance, so live updates work with several replicas behind
 * a load balancer. Sync mode (tests, no RabbitMQ): delivered in-process.
 */
public interface PaymentEventPublisher {
    void publish(PaymentEvent event);
}
