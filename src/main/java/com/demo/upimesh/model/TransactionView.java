package com.demo.upimesh.model;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/**
 * What the API returns for a transaction. A plain record, so the JSON shape
 * does not change when the database entity changes, and no lazy-loading
 * happens while the response is being written.
 */
public record TransactionView(
        Long id,
        String packetHash,
        TransactionStatus status,
        String failureReason,
        String senderVpa,
        String receiverVpa,
        BigDecimal amount,
        Instant signedAt,
        Instant receivedAt,
        Instant completedAt,
        String bridgeNodeId,
        int hopCount,
        List<Event> history) {

    public record Event(TransactionStatus from, TransactionStatus to, String reason, Instant at) {}

    public static TransactionView from(Transaction tx) {
        return new TransactionView(
                tx.getId(), tx.getPacketHash(), tx.getStatus(), tx.getFailureReason(),
                tx.getSenderVpa(), tx.getReceiverVpa(), tx.getAmount(),
                tx.getSignedAt(), tx.getReceivedAt(), tx.getCompletedAt(),
                tx.getBridgeNodeId(), tx.getHopCount(),
                tx.getHistory().stream()
                        .map(e -> new Event(e.getFromStatus(), e.getToStatus(), e.getReason(), e.getOccurredAt()))
                        .toList());
    }
}
