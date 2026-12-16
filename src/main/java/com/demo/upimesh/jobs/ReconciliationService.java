package com.demo.upimesh.jobs;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Ledger reconciliation, the check every bank runs (usually nightly; here every
 * 5 minutes so you can see it). For every account:
 *
 *     balance  ==  opening_balance + settled money received - settled money sent
 *
 * A mismatch means money appeared or vanished outside the ledger: a bug, a
 * manual UPDATE, a lost write. It is logged as an ERROR, exported as a metric,
 * and fires the ReconciliationMismatch alert.
 *
 * One SQL statement, so PostgreSQL evaluates it on a single consistent snapshot
 * even while payments are settling.
 */
@Service
public class ReconciliationService {

    private static final Logger log = LoggerFactory.getLogger(ReconciliationService.class);

    private static final String QUERY = """
            select a.vpa, a.balance, a.opening_balance,
                   coalesce((select sum(t.amount) from transactions t
                             where t.status = 'SETTLED' and t.receiver_vpa = a.vpa), 0) as received,
                   coalesce((select sum(t.amount) from transactions t
                             where t.status = 'SETTLED' and t.sender_vpa = a.vpa), 0) as sent
            from accounts a
            order by a.vpa""";

    private final JdbcTemplate jdbc;
    private final AtomicInteger lastMismatches = new AtomicInteger();
    private final AtomicLong lastRunEpochSeconds = new AtomicLong();

    public ReconciliationService(JdbcTemplate jdbc, MeterRegistry registry) {
        this.jdbc = jdbc;
        Gauge.builder("upi.reconciliation.mismatches", lastMismatches, AtomicInteger::get)
                .description("Accounts whose balance disagrees with the ledger (last run)")
                .register(registry);
        Gauge.builder("upi.reconciliation.last.run", lastRunEpochSeconds, AtomicLong::get)
                .description("Unix time of the last reconciliation run")
                .baseUnit("seconds")
                .register(registry);
    }

    @Scheduled(fixedDelayString = "${upi.jobs.reconcile-ms:300000}", initialDelay = 30000)
    @SchedulerLock(name = "reconciliation", lockAtMostFor = "PT5M")
    public void scheduled() {
        run();
    }

    public Report run() {
        List<AccountCheck> checks = jdbc.query(QUERY, (rs, i) -> {
            BigDecimal balance = rs.getBigDecimal("balance");
            BigDecimal expected = rs.getBigDecimal("opening_balance")
                    .add(rs.getBigDecimal("received"))
                    .subtract(rs.getBigDecimal("sent"));
            return new AccountCheck(rs.getString("vpa"), balance, expected, balance.compareTo(expected) == 0);
        });
        List<AccountCheck> bad = checks.stream().filter(c -> !c.ok()).toList();
        BigDecimal total = checks.stream().map(AccountCheck::balance).reduce(BigDecimal.ZERO, BigDecimal::add);

        lastMismatches.set(bad.size());
        lastRunEpochSeconds.set(Instant.now().getEpochSecond());
        if (bad.isEmpty()) {
            log.info("Reconciliation OK: {} accounts, total balance ₹{}", checks.size(), total);
        } else {
            bad.forEach(c -> log.error("RECONCILIATION MISMATCH {}: balance ₹{} but ledger says ₹{}",
                    c.vpa(), c.balance(), c.expected()));
        }
        return new Report(Instant.now(), checks.size(), bad.size(), total, checks);
    }

    public record AccountCheck(String vpa, BigDecimal balance, BigDecimal expected, boolean ok) {}

    public record Report(Instant at, int accounts, int mismatches, BigDecimal totalBalance, List<AccountCheck> details) {}
}
