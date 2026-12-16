package com.demo.upimesh.events;

import com.demo.upimesh.model.AppUser;
import com.demo.upimesh.model.AppUserRepository;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Component;

import java.util.Objects;
import java.util.stream.Stream;

/**
 * Pushes payment events to browsers connected to THIS instance:
 *   /user/queue/payments  the sender and the receiver (each only sees their own)
 *   /topic/ledger         admins (every payment)
 */
@Component
public class LiveNotifier {

    public static final String USER_QUEUE = "/queue/payments";
    public static final String ADMIN_TOPIC = "/topic/ledger";

    private final SimpMessagingTemplate stomp;
    private final AppUserRepository users;

    public LiveNotifier(SimpMessagingTemplate stomp, AppUserRepository users) {
        this.stomp = stomp;
        this.users = users;
    }

    public void deliver(PaymentEvent event) {
        Stream.of(event.senderVpa(), event.receiverVpa())
                .filter(Objects::nonNull)
                .distinct()
                .flatMap(vpa -> users.findByVpa(vpa).stream())
                .map(AppUser::getUsername)
                .forEach(username -> stomp.convertAndSendToUser(username, USER_QUEUE, event));
        stomp.convertAndSend(ADMIN_TOPIC, event);
    }
}
