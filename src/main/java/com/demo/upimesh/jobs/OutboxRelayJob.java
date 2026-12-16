package com.demo.upimesh.jobs;

import com.demo.upimesh.model.OutboxRepository;
import com.demo.upimesh.queue.SettlementPublisher;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.Limit;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * Background jobs that keep the outbox -> queue -> worker pipeline honest.
 *
 * relay   (every 2 s)  publish accepted payments whose immediate publish failed
 *                      (RabbitMQ was down): "at least once", never "maybe never".
 * rescue  (every 30 s) re-send payments published > 2 min ago that are still not
 *                      finished (message lost, or dead-lettered after a DB outage).
 *                      Gives up after 5 sends: then a human looks (metric + alert).
 * cleanup (every 60 s) delete the ciphertexts of finished payments.
 */
@Component
@ConditionalOnProperty(name = "upi.ingest.mode", havingValue = "async", matchIfMissing = true)
public class OutboxRelayJob {

    static final int MAX_PUBLISHES = 5;
    private static final Duration RELAY_GRACE = Duration.ofSeconds(1);
    private static final Duration STUCK_AFTER = Duration.ofMinutes(2);
    private static final Logger log = LoggerFactory.getLogger(OutboxRelayJob.class);

    private final OutboxRepository outbox;
    private final SettlementPublisher publisher;

    public OutboxRelayJob(OutboxRepository outbox, SettlementPublisher publisher, MeterRegistry registry) {
        this.outbox = outbox;
        this.publisher = publisher;
        Gauge.builder("upi.outbox.unpublished", outbox, OutboxRepository::countByPublishedAtIsNull)
                .description("Accepted payments not yet confirmed by RabbitMQ")
                .register(registry);
        Gauge.builder("upi.outbox.given.up", outbox, o -> o.countGivenUp(MAX_PUBLISHES))
                .description("Unfinished payments re-sent the maximum number of times")
                .register(registry);
    }

    @Scheduled(fixedDelayString = "${upi.jobs.outbox-relay-ms:2000}", initialDelay = 5000)
    @SchedulerLock(name = "outbox-relay", lockAtMostFor = "PT1M")
    public void relay() {
        publishAll(outbox.findUnpublished(Instant.now().minus(RELAY_GRACE), Limit.of(200)), "relayed");
    }

    @Scheduled(fixedDelayString = "${upi.jobs.outbox-rescue-ms:30000}", initialDelay = 15000)
    @SchedulerLock(name = "outbox-rescue", lockAtMostFor = "PT1M")
    public void rescueStuck() {
        publishAll(outbox.findStuck(Instant.now().minus(STUCK_AFTER), MAX_PUBLISHES, Limit.of(100)), "re-sent (stuck)");
    }

    @Scheduled(fixedDelayString = "${upi.jobs.outbox-cleanup-ms:60000}", initialDelay = 20000)
    @SchedulerLock(name = "outbox-cleanup", lockAtMostFor = "PT2M")
    public void cleanup() {
        int deleted = outbox.deleteFinished();
        if (deleted > 0) {
            log.info("Outbox cleanup: deleted {} ciphertexts of finished payments", deleted);
        }
    }

    private void publishAll(List<Long> ids, String what) {
        int ok = 0;
        for (Long id : ids) {
            try {
                publisher.publish(id);
                ok++;
            } catch (Exception e) {
                log.warn("Outbox: RabbitMQ still unavailable ({}); {} of {} {}", e.getMessage(), ok, ids.size(), what);
                return; // broker down: stop here, try again next run
            }
        }
        if (ok > 0) {
            log.info("Outbox: {} payment(s) {}", ok, what);
        }
    }
}
