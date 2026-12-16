package com.demo.upimesh.service;

import com.demo.upimesh.crypto.HybridCryptoService;
import com.demo.upimesh.crypto.ServerKeyHolder;
import com.demo.upimesh.model.MeshPacket;
import com.demo.upimesh.model.PaymentInstruction;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;

/**
 * Simulates the sender's phone: builds and encrypts a payment packet.
 * (Demo accounts are seeded by the Flyway migration V5, not here.)
 */
@Service
public class DemoService {

    private final HybridCryptoService crypto;
    private final ServerKeyHolder serverKey;

    public DemoService(HybridCryptoService crypto, ServerKeyHolder serverKey) {
        this.crypto = crypto;
        this.serverKey = serverKey;
    }

    /**
     *   1. Build a PaymentInstruction with a fresh nonce + signedAt timestamp.
     *   2. Encrypt with the server's public key (hybrid RSA+AES).
     *   3. Wrap in a MeshPacket with TTL.
     *
     * In a real Android app this exact logic would run on the phone, using a
     * copy of the server's public key cached during an earlier online session.
     */
    public MeshPacket createPacket(String senderVpa, String receiverVpa,
                                   BigDecimal amount, String pin, int ttl) throws Exception {
        return createPacket(new PaymentInstruction(
                senderVpa,
                receiverVpa,
                amount,
                HybridCryptoService.sha256Hex(pin.getBytes(StandardCharsets.UTF_8)),
                UUID.randomUUID().toString(),       // nonce: makes every payment's ciphertext unique
                Instant.now().toEpochMilli()        // signedAt: used for the freshness check
        ), ttl);
    }

    /** Encrypt an already-built instruction (tests use this to craft edge cases). */
    public MeshPacket createPacket(PaymentInstruction instruction, int ttl) throws Exception {
        MeshPacket packet = new MeshPacket();
        packet.setPacketId(UUID.randomUUID().toString());
        packet.setTtl(ttl);
        packet.setCreatedAt(Instant.now().toEpochMilli());
        packet.setCiphertext(crypto.encrypt(instruction, serverKey.getPublicKey()));
        return packet;
    }
}
