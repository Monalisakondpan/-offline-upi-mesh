package com.demo.upimesh.service;

import com.demo.upimesh.model.PaymentInstruction;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Structural checks on a decrypted instruction, before anything is stored.
 *
 * Anyone holding the server's public key can encrypt a packet, so a packet
 * that decrypts correctly can still contain garbage (missing fields, a
 * 10,000-character "VPA", HTML). This rejects malformed input as FAILED.
 * Business rules (balance, limits, unknown accounts) are SettlementService's job.
 */
final class PaymentInstructionValidator {

    private static final Pattern VPA = Pattern.compile("^[A-Za-z0-9._-]{2,64}@[A-Za-z0-9]{2,32}$");
    /** The phone sends SHA-256(PIN) as 64 lower-case hex characters. */
    private static final Pattern SHA256_HEX = Pattern.compile("^[0-9a-f]{64}$");
    /** NUMERIC(19,2) holds at most 17 digits before the decimal point. */
    private static final int MAX_INTEGER_DIGITS = 17;

    private PaymentInstructionValidator() {}

    /** @return a reason code if the instruction is malformed, empty if it is well-formed. */
    static Optional<String> problem(PaymentInstruction p) {
        if (p == null) return Optional.of("missing_instruction");
        if (p.getSenderVpa() == null || !VPA.matcher(p.getSenderVpa()).matches()) {
            return Optional.of("malformed_sender_vpa");
        }
        if (p.getReceiverVpa() == null || !VPA.matcher(p.getReceiverVpa()).matches()) {
            return Optional.of("malformed_receiver_vpa");
        }
        BigDecimal amount = p.getAmount();
        if (amount == null || amount.scale() > 2 || amount.precision() - amount.scale() > MAX_INTEGER_DIGITS) {
            return Optional.of("malformed_amount");
        }
        if (p.getSignedAt() == null) return Optional.of("missing_signed_at");
        if (p.getNonce() == null || p.getNonce().isBlank()) return Optional.of("missing_nonce");
        if (p.getPinHash() == null || !SHA256_HEX.matcher(p.getPinHash()).matches()) {
            return Optional.of("malformed_pin");
        }
        return Optional.empty();
    }
}
