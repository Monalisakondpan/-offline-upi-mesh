package com.demo.upimesh.queue;

import org.springframework.amqp.core.*;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * RabbitMQ topology (declared on startup; declaring is idempotent).
 *
 * <pre>
 *  bridge upload ─► [upi.settlement] ─► upi.settlement.q (quorum) ─► SettlementWorker ×4..8
 *                       direct            │ after 3 failed attempts
 *                                         ▼
 *                   [upi.settlement.dlx] ─► upi.settlement.dlq   (inspect / replay by hand)
 *
 *  worker finished ─► [upi.events] ─► one temporary queue per app instance ─► WebSocket clients
 *                       fanout
 * </pre>
 *
 * Quorum queues are replicated (Raft) and durable: the recommended queue type
 * for data that must not be lost. Messages carry only the transaction id; the
 * encrypted packet stays in the database outbox.
 */
@Configuration
@ConditionalOnProperty(name = "upi.ingest.mode", havingValue = "async", matchIfMissing = true)
public class QueueConfig {

    public static final String SETTLEMENT_EXCHANGE = "upi.settlement";
    public static final String SETTLEMENT_QUEUE = "upi.settlement.q";
    public static final String SETTLEMENT_ROUTING_KEY = "settle";
    public static final String DEAD_LETTER_EXCHANGE = "upi.settlement.dlx";
    public static final String DEAD_LETTER_QUEUE = "upi.settlement.dlq";
    public static final String EVENTS_EXCHANGE = "upi.events";

    @Bean
    DirectExchange settlementExchange() {
        return new DirectExchange(SETTLEMENT_EXCHANGE);
    }

    @Bean
    Queue settlementQueue() {
        return QueueBuilder.durable(SETTLEMENT_QUEUE)
                .quorum()
                .deadLetterExchange(DEAD_LETTER_EXCHANGE)
                .build();
    }

    @Bean
    Binding settlementBinding() {
        return BindingBuilder.bind(settlementQueue()).to(settlementExchange()).with(SETTLEMENT_ROUTING_KEY);
    }

    @Bean
    FanoutExchange deadLetterExchange() {
        return new FanoutExchange(DEAD_LETTER_EXCHANGE);
    }

    @Bean
    Queue deadLetterQueue() {
        return QueueBuilder.durable(DEAD_LETTER_QUEUE).quorum().build();
    }

    @Bean
    Binding deadLetterBinding() {
        return BindingBuilder.bind(deadLetterQueue()).to(deadLetterExchange());
    }

    @Bean
    FanoutExchange eventsExchange() {
        return new FanoutExchange(EVENTS_EXCHANGE);
    }

    /** Exclusive, auto-deleted, server-named: disappears when this instance stops. */
    @Bean
    Queue paymentEventsQueue() {
        return new AnonymousQueue(new Base64UrlNamingStrategy("upi.events.instance-"));
    }

    @Bean
    Binding paymentEventsBinding() {
        return BindingBuilder.bind(paymentEventsQueue()).to(eventsExchange());
    }

    /** Messages as readable JSON (visible in the RabbitMQ management UI). */
    @Bean
    MessageConverter jsonMessageConverter() {
        Jackson2JsonMessageConverter converter = new Jackson2JsonMessageConverter();
        converter.setAlwaysConvertToInferredType(true);
        return converter;
    }
}
