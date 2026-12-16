package com.demo.upimesh.notify;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * notification-service: holds the browsers' long-lived WebSocket connections
 * and pushes "your payment finished" to them.
 *
 * Why a service of its own: WebSocket connections are long-lived and scale
 * with the number of people online, not with payments per second. Keeping
 * them out of payment-service means payment-service can be restarted or
 * scaled without dropping everyone's live connection, and the other way round.
 *
 * Fed by RabbitMQ: payment-service publishes to the fanout exchange upi.events;
 * every replica of this service has its own queue on it, so each replica gets
 * every event and delivers it to the browsers connected to that replica.
 */
@SpringBootApplication
public class NotificationServiceApplication {
    public static void main(String[] args) {
        SpringApplication.run(NotificationServiceApplication.class, args);
    }
}
