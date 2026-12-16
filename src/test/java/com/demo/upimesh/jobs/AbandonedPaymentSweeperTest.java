package com.demo.upimesh.jobs;

import com.demo.upimesh.model.TransactionRepository;
import com.demo.upimesh.model.TransactionStatus;
import com.demo.upimesh.service.LedgerService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.time.Duration;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** A payment that was recorded but never finished is closed, once, and nothing else is touched. */
@SpringBootTest
@ActiveProfiles("test")
class AbandonedPaymentSweeperTest {

    @Autowired private LedgerService ledger;
    @Autowired private TransactionRepository transactions;

    @Test
    void unfinishedPaymentWithNothingToRetryItIsClosedAsFailed() throws Exception {
        // Recorded (RECEIVED) and then the process "died": no outbox row, no settlement.
        long stuck = ledger.openOrResume("hash-" + UUID.randomUUID(), "bridge-x", 1).orElseThrow();
        Thread.sleep(20);
        AbandonedPaymentSweeper sweeper = new AbandonedPaymentSweeper(
                transactions, ledger, new SimpleMeterRegistry(), Duration.ofMillis(10));

        assertTrue(sweeper.sweep() >= 1);

        var tx = transactions.findById(stuck).orElseThrow();
        assertEquals(TransactionStatus.FAILED, tx.getStatus());
        assertEquals(AbandonedPaymentSweeper.REASON, tx.getFailureReason());
        assertEquals(0, sweeper.sweep(), "a second run finds nothing: finished payments are never touched");
    }

    @Test
    void recentPaymentsAreLeftAlone() {
        long fresh = ledger.openOrResume("hash-" + UUID.randomUUID(), "bridge-y", 1).orElseThrow();
        new AbandonedPaymentSweeper(transactions, ledger, new SimpleMeterRegistry(), Duration.ofMinutes(15)).sweep();
        assertEquals(TransactionStatus.RECEIVED, transactions.findById(fresh).orElseThrow().getStatus());
    }
}
