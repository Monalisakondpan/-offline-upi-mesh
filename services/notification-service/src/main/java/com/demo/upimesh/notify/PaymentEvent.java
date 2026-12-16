package com.demo.upimesh.notify;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * The message payment-service publishes when a payment reaches a final state
 * (its PaymentEvent, as JSON). No PIN hash, no ciphertext.
 */
public record PaymentEvent(
        long transactionId,
        String status,
        String reason,
        String senderVpa,
        String receiverVpa,
        BigDecimal amount,
        Instant completedAt,
        long processingMillis) {}
