package com.demo.upimesh.observability;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.Duration;

/**
 * Business metrics, exported at /actuator/prometheus. Prometheus names on the right.
 *
 * | Metric                                  | Prometheus name                              |
 * |-----------------------------------------|----------------------------------------------|
 * | packets by outcome and reason           | upi_ingest_total{outcome,reason}             |
 * | time to process one packet              | upi_ingest_duration_seconds_bucket{outcome}  |
 * | rupees settled                          | upi_settled_amount_rupees_total              |
 * | settlement retries after lock conflicts | upi_settlement_retries_total                 |
 * | PINs locked after too many wrong tries  | upi_pin_lockouts_total                       |
 * | logins                                  | upi_auth_logins_total{result}                |
 * | requests refused by a rate limit        | upi_ratelimit_rejected_total{group}          |
 * | received -> final state (queue lag)     | upi_settlement_lag_seconds_bucket            |
 *
 * Tag values come from small fixed sets (outcome and reason codes, never
 * user ids or packet hashes), so the number of time series stays bounded.
 */
@Component
public class PaymentMetrics {

    private final MeterRegistry registry;
    private final Counter settledAmount;
    private final Counter settlementRetries;
    private final Counter pinLockouts;

    public PaymentMetrics(MeterRegistry registry) {
        this.registry = registry;
        this.settledAmount = Counter.builder("upi.settled.amount")
                .baseUnit("rupees")
                .description("Total money moved by settled payments")
                .register(registry);
        this.settlementRetries = Counter.builder("upi.settlement.retries")
                .description("Settlement attempts repeated after an optimistic-lock conflict")
                .register(registry);
        this.pinLockouts = Counter.builder("upi.pin.lockouts")
                .description("Accounts whose UPI PIN was locked after too many wrong attempts")
                .register(registry);
    }

    public void ingested(String outcome, String reason, Duration took) {
        String reasonTag = reason == null || reason.isBlank() ? "none" : reason;
        Counter.builder("upi.ingest")
                .description("Packets delivered by bridges, by outcome")
                .tag("outcome", outcome)
                .tag("reason", reasonTag)
                .register(registry)
                .increment();
        Timer.builder("upi.ingest.duration")
                .description("Time to process one delivered packet")
                .tag("outcome", outcome)
                .publishPercentileHistogram()
                .register(registry)
                .record(took);
    }

    /** Time from a bridge delivering the packet to it reaching a final state. */
    public void settlementLag(Duration lag) {
        Timer.builder("upi.settlement.lag")
                .description("From packet received to SETTLED/REJECTED/FAILED (includes time in the queue)")
                .publishPercentileHistogram()
                .register(registry)
                .record(lag);
    }

    public void settled(BigDecimal amount) {
        settledAmount.increment(amount.doubleValue());
    }

    public void settlementRetried() {
        settlementRetries.increment();
    }

    public void pinLocked() {
        pinLockouts.increment();
    }

    public void login(boolean success) {
        Counter.builder("upi.auth.logins")
                .description("Login attempts")
                .tag("result", success ? "success" : "failure")
                .register(registry)
                .increment();
    }

    public void rateLimited(String group) {
        Counter.builder("upi.ratelimit.rejected")
                .description("Requests refused with HTTP 429")
                .tag("group", group)
                .register(registry)
                .increment();
    }
}
