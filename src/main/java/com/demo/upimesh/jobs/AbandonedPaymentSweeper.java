package com.demo.upimesh.jobs;

import com.demo.upimesh.model.TransactionRepository;
import com.demo.upimesh.service.LedgerService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Limit;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * Closes payments that were recorded but can never finish: still RECEIVED or
 * DECRYPTED after 15 minutes, with no outbox entry to re-send them (for example
 * the process died mid-request in sync mode, or rows from before the outbox).
 *
 * They are marked FAILED ("abandoned"). That is safe: money only moves in the
 * same database transaction that sets SETTLED, so an unfinished payment never
 * moved any. Without this they would sit "in flight" forever.
 */
@Component
public class AbandonedPaymentSweeper {

    private static final Logger log = LoggerFactory.getLogger(AbandonedPaymentSweeper.class);
    static final String REASON = "abandoned";

    private final TransactionRepository transactions;
    private final LedgerService ledger;
    private final Duration maxAge;
    private final Counter swept;

    public AbandonedPaymentSweeper(TransactionRepository transactions, LedgerService ledger, MeterRegistry registry,
                                   @Value("${upi.jobs.abandoned-after:PT15M}") Duration maxAge) {
        this.transactions = transactions;
        this.ledger = ledger;
        this.maxAge = maxAge;
        this.swept = Counter.builder("upi.payments.abandoned")
                .description("Unfinished payments closed as FAILED by the sweeper")
                .register(registry);
    }

    @Scheduled(fixedDelayString = "${upi.jobs.sweep-ms:60000}", initialDelayString = "${upi.jobs.sweep-ms:60000}")
    @SchedulerLock(name = "abandoned-sweeper", lockAtMostFor = "PT2M")
    public void scheduledSweep() {
        sweep();
    }

    /** One pass; returns how many payments were closed. */
    public int sweep() {
        List<Long> ids = transactions.findAbandoned(Instant.now().minus(maxAge), Limit.of(500));
        for (Long id : ids) {
            ledger.markFailed(id, REASON);
        }
        if (!ids.isEmpty()) {
            swept.increment(ids.size());
            log.warn("Closed {} abandoned payment(s) as FAILED (unfinished for over {})", ids.size(), maxAge);
        }
        return ids.size();
    }
}
