package com.demo.upimesh.mesh.phone;

import java.math.BigDecimal;

/**
 * The secret inside a packet. Field names are the contract with payment-service,
 * which decrypts and parses it (PhoneCryptoTest checks the JSON shape).
 *
 * @param pinHash  SHA-256 of the UPI PIN; the bank compares it with its BCrypt hash
 * @param nonce    unique per payment, so two identical payments encrypt differently
 * @param signedAt epoch millis; the bank refuses stale packets (replay protection)
 */
public record PaymentInstruction(String senderVpa, String receiverVpa, BigDecimal amount,
                                 String pinHash, String nonce, long signedAt) {}
