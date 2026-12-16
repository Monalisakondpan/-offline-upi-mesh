package com.demo.upimesh.model;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.math.BigDecimal;

import static com.demo.upimesh.model.TransactionStatus.*;
import static org.junit.jupiter.api.Assertions.*;

/** Plain unit tests for the state machine: no Spring, no database. */
class TransactionStatusTest {

    @Test
    void allowedTransitions() {
        assertTrue(RECEIVED.canTransitionTo(DECRYPTED));
        assertTrue(RECEIVED.canTransitionTo(FAILED));
        assertTrue(DECRYPTED.canTransitionTo(SETTLED));
        assertTrue(DECRYPTED.canTransitionTo(REJECTED));
        assertTrue(DECRYPTED.canTransitionTo(FAILED));
    }

    @Test
    void cannotSkipDecryption() {
        assertFalse(RECEIVED.canTransitionTo(SETTLED));
        assertFalse(RECEIVED.canTransitionTo(REJECTED));
    }

    @ParameterizedTest
    @EnumSource(value = TransactionStatus.class, names = {"SETTLED", "REJECTED", "FAILED"})
    void finalStatesHaveNoWayOut(TransactionStatus terminal) {
        assertTrue(terminal.isFinal());
        for (TransactionStatus next : TransactionStatus.values()) {
            assertFalse(terminal.canTransitionTo(next), terminal + " -> " + next + " must be forbidden");
        }
    }

    @Test
    void transactionRecordsEveryStepInItsHistory() {
        Transaction tx = Transaction.received("hash", "bridge-1", 2);
        tx.markDecrypted(new PaymentInstruction("alice@demo", "bob@demo",
                new BigDecimal("10.00"), "pin", "nonce", System.currentTimeMillis()));
        tx.transitionTo(SETTLED, null);

        assertEquals(SETTLED, tx.getStatus());
        assertNotNull(tx.getCompletedAt());
        assertEquals(3, tx.getHistory().size());
        assertNull(tx.getHistory().get(0).getFromStatus());
        assertEquals(RECEIVED, tx.getHistory().get(0).getToStatus());
        assertEquals(DECRYPTED, tx.getHistory().get(1).getToStatus());
        assertEquals(SETTLED, tx.getHistory().get(2).getToStatus());
    }

    @Test
    void settledTransactionCanNeverBeRejected() {
        Transaction tx = Transaction.received("hash", "bridge-1", 1);
        tx.markDecrypted(new PaymentInstruction("alice@demo", "bob@demo",
                new BigDecimal("10.00"), "pin", "nonce", System.currentTimeMillis()));
        tx.transitionTo(SETTLED, null);

        assertThrows(IllegalStateTransitionException.class,
                () -> tx.transitionTo(REJECTED, "insufficient_funds"));
        assertEquals(SETTLED, tx.getStatus(), "a refused transition must not change anything");
        assertEquals(3, tx.getHistory().size());
    }

    @Test
    void rejectionStoresTheReason() {
        Transaction tx = Transaction.received("hash", "bridge-1", 1);
        tx.markDecrypted(new PaymentInstruction("dave@demo", "bob@demo",
                new BigDecimal("9999.00"), "pin", "nonce", System.currentTimeMillis()));
        tx.transitionTo(REJECTED, "insufficient_funds");

        assertEquals("insufficient_funds", tx.getFailureReason());
        assertEquals("insufficient_funds", tx.getHistory().get(2).getReason());
    }
}
