package com.demo.upimesh.notify;

import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Component;

import java.util.Objects;
import java.util.stream.Stream;

/**
 * Receives every finished payment from RabbitMQ and pushes it to the browsers
 * connected to THIS replica:
 *   /user/queue/payments  the sender and the receiver (each sees only their own)
 *   /topic/ledger         admins (every payment)
 *
 * WebSocket sessions are named by the user's VPA (StompAuthInterceptor), so
 * routing needs no database lookup: the event already carries both VPAs.
 */
@Component
public class LiveNotifier {

    private static final Logger log = LoggerFactory.getLogger(LiveNotifier.class);
    public static final String USER_QUEUE = "/queue/payments";
    public static final String ADMIN_TOPIC = "/topic/ledger";

    private final SimpMessagingTemplate stomp;
    private final MeterRegistry metrics;

    public LiveNotifier(SimpMessagingTemplate stomp, MeterRegistry metrics) {
        this.stomp = stomp;
        this.metrics = metrics;
    }

    @RabbitListener(queues = "#{replicaEventsQueue.name}")
    public void onPaymentEvent(PaymentEvent event) {
        deliver(event);
    }

    public void deliver(PaymentEvent event) {
        Stream.of(event.senderVpa(), event.receiverVpa())
                .filter(Objects::nonNull)
                .distinct()
                .forEach(vpa -> stomp.convertAndSendToUser(vpa, USER_QUEUE, event));
        stomp.convertAndSend(ADMIN_TOPIC, event);
        metrics.counter("upi.notifications.delivered", "status", String.valueOf(event.status())).increment();
        log.debug("Pushed tx {} ({}) to {} / {}", event.transactionId(), event.status(),
                event.senderVpa(), event.receiverVpa());
    }
}
