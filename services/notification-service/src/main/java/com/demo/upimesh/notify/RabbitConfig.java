package com.demo.upimesh.notify;

import org.springframework.amqp.core.*;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.amqp.support.converter.MessageConverter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * <pre>
 *  payment-service ─► [upi.events] fanout ─► upi.events.notify-XXXX (this replica)  ─► its browsers
 *                                         └─► upi.events.notify-YYYY (other replica) ─► its browsers
 * </pre>
 * Each replica declares its own exclusive, auto-delete queue: it vanishes when
 * the replica stops, so nothing piles up for a replica that no longer exists.
 */
@Configuration
public class RabbitConfig {

    public static final String EVENTS_EXCHANGE = "upi.events";

    /** Same declaration as payment-service's (declaring is idempotent). */
    @Bean
    FanoutExchange eventsExchange() {
        return new FanoutExchange(EVENTS_EXCHANGE);
    }

    @Bean
    Queue replicaEventsQueue() {
        return new AnonymousQueue(new Base64UrlNamingStrategy("upi.events.notify-"));
    }

    @Bean
    Binding replicaEventsBinding(Queue replicaEventsQueue, FanoutExchange eventsExchange) {
        return BindingBuilder.bind(replicaEventsQueue).to(eventsExchange);
    }

    @Bean
    MessageConverter jsonMessageConverter(ObjectMapper objectMapper) {
        Jackson2JsonMessageConverter converter = new Jackson2JsonMessageConverter(objectMapper);
        // Read the JSON as our own PaymentEvent, whatever class name the publisher put in the headers.
        converter.setAlwaysConvertToInferredType(true);
        return converter;
    }
}
