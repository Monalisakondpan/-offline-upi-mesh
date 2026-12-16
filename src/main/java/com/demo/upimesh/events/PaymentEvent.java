package com.demo.upimesh.events;

import com.demo.upimesh.model.Transaction;
import com.demo.upimesh.model.TransactionStatus;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * "This payment reached a final state." Published once per finished payment and
 * pushed to the sender's and receiver's dashboards (and the admin's) over WebSocket.
 * Contains no secrets: no PIN hash, no ciphertext.
 */
public record PaymentEvent(
        long transactionId,
        TransactionStatus status,
        String reason,
        String senderVpa,
        String receiverVpa,
        BigDecimal amount,
        Instant completedAt,
        long processingMillis) {

    public static PaymentEvent of(Transaction tx) {
        long millis = tx.getCompletedAt() == null ? 0
                : Math.max(0, tx.getCompletedAt().toEpochMilli() - tx.getReceivedAt().toEpochMilli());
        return new PaymentEvent(tx.getId(), tx.getStatus(), tx.getFailureReason(),
                tx.getSenderVpa(), tx.getReceiverVpa(), tx.getAmount(), tx.getCompletedAt(), millis);
    }
}
