package com.demo.upimesh.service;

import com.demo.upimesh.crypto.HybridCryptoService;
import com.demo.upimesh.model.MeshPacket;
import com.demo.upimesh.model.PaymentInstruction;
import com.demo.upimesh.model.Transaction;
import com.demo.upimesh.model.TransactionStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;

/**
 * The server-side pipeline for one packet delivered by a bridge node:
 *
 * <pre>
 *  1. hash the ciphertext (SHA-256)
 *  2. claim the hash in the idempotency cache      taken      -> DUPLICATE_DROPPED
 *  3. open a RECEIVED row in the ledger            final row  -> DUPLICATE_DROPPED
 *                                                  (the database still remembers packets
 *                                                   after the cache is lost on restart)
 *  4. decrypt                                      fails      -> FAILED  / INVALID
 *  5. validate the decrypted fields                malformed  -> FAILED  / INVALID
 *  6. mark DECRYPTED, then check freshness         too old    -> FAILED  / INVALID
 *  7. settle                                       SETTLED or REJECTED
 * </pre>
 *
 * If something unexpected breaks (database down, a concurrent update), the
 * cache claim is released and ERROR is returned: the packet itself may be fine,
 * so a later delivery of the same packet resumes from the last saved state.
 */
@Service
public class BridgeIngestionService {

    private static final Logger log = LoggerFactory.getLogger(BridgeIngestionService.class);

    /** Packets "signed" more than this far in the future are rejected (clock-skew tolerance). */
    private static final long MAX_CLOCK_SKEW_SECONDS = 300;

    /** Settlement attempts when concurrent payments touch the same account row. */
    private static final int MAX_SETTLE_ATTEMPTS = 4;

    private final HybridCryptoService crypto;
    private final IdempotencyService idempotency;
    private final LedgerService ledger;
    private final SettlementService settlement;
    private final long maxAgeSeconds;

    public BridgeIngestionService(HybridCryptoService crypto,
                                  IdempotencyService idempotency,
                                  LedgerService ledger,
                                  SettlementService settlement,
                                  @Value("${upi.mesh.packet-max-age-seconds:86400}") long maxAgeSeconds) {
        this.crypto = crypto;
        this.idempotency = idempotency;
        this.ledger = ledger;
        this.settlement = settlement;
        this.maxAgeSeconds = maxAgeSeconds;
    }

    public IngestResult ingest(MeshPacket packet, String bridgeNodeId, int hopCount) {
        if (packet == null || packet.getCiphertext() == null || packet.getCiphertext().isBlank()) {
            return IngestResult.invalid(null, null, "missing_ciphertext");
        }
        String packetHash = crypto.hashCiphertext(packet.getCiphertext());
        String shortHash = packetHash.substring(0, 12) + "...";

        // ---- 2. Fast duplicate gate (in-memory; Redis in a later phase) ----
        if (!idempotency.claim(packetHash)) {
            log.info("DUPLICATE packet {} from bridge {} (cache), dropped", shortHash, bridgeNodeId);
            return IngestResult.duplicate(packetHash);
        }

        try {
            // ---- 3. Durable duplicate gate + RECEIVED row ----
            Optional<Long> opened;
            try {
                opened = ledger.openOrResume(packetHash, bridgeNodeId, hopCount);
            } catch (DataIntegrityViolationException raceWithAnotherInstance) {
                opened = Optional.empty();
            }
            if (opened.isEmpty()) {
                log.info("DUPLICATE packet {} from bridge {} (already in ledger), dropped", shortHash, bridgeNodeId);
                return IngestResult.duplicate(packetHash);
            }
            long txId = opened.get();

            // ---- 4. Decrypt (also verifies the AES-GCM tag: any tampering fails here) ----
            PaymentInstruction instruction;
            try {
                instruction = crypto.decrypt(packet.getCiphertext());
            } catch (Exception e) {
                log.warn("Decryption failed for packet {} (tx {}): {}", shortHash, txId, e.getMessage());
                return fail(txId, packetHash, "decryption_failed");
            }

            // ---- 5. Structural validation ----
            Optional<String> malformed = PaymentInstructionValidator.problem(instruction);
            if (malformed.isPresent()) {
                log.warn("Malformed instruction in packet {} (tx {}): {}", shortHash, txId, malformed.get());
                return fail(txId, packetHash, malformed.get());
            }
            ledger.markDecrypted(txId, instruction);

            // ---- 6. Freshness (replay protection; signedAt is inside the encrypted payload) ----
            long ageSeconds = (Instant.now().toEpochMilli() - instruction.getSignedAt()) / 1000;
            if (ageSeconds > maxAgeSeconds) {
                log.warn("Packet {} (tx {}) too old ({}s), rejected", shortHash, txId, ageSeconds);
                return fail(txId, packetHash, "stale_packet");
            }
            if (ageSeconds < -MAX_CLOCK_SKEW_SECONDS) {
                return fail(txId, packetHash, "future_dated");
            }

            // ---- 7. Settle ----
            Transaction tx = settleWithRetry(txId, instruction.getPinHash(), shortHash);
            return tx.getStatus() == TransactionStatus.SETTLED
                    ? IngestResult.settled(packetHash, txId)
                    : IngestResult.rejected(packetHash, txId, tx.getFailureReason());

        } catch (Exception e) {
            // Not the packet's fault: let a later delivery of it try again.
            idempotency.release(packetHash);
            log.error("Ingestion error for packet {} from bridge {}; claim released for retry",
                    shortHash, bridgeNodeId, e);
            return IngestResult.error(packetHash);
        }
    }

    /**
     * Two payments from the same sender settling at the same moment both
     * update the sender's balance row; the @Version check makes the second
     * commit fail rather than overwrite the first. That is a normal race, not
     * an error, so run the settlement again on fresh data: each attempt is
     * its own database transaction. Gives up after a few tries (the bridge then
     * gets ERROR and retries later).
     */
    private Transaction settleWithRetry(long txId, String pinHash, String shortHash) throws InterruptedException {
        for (int attempt = 1; ; attempt++) {
            try {
                return settlement.settle(txId, pinHash);
            } catch (OptimisticLockingFailureException conflict) {
                if (attempt >= MAX_SETTLE_ATTEMPTS) {
                    throw conflict;
                }
                log.info("Concurrent update while settling packet {} (attempt {}), retrying", shortHash, attempt);
                Thread.sleep(ThreadLocalRandom.current().nextLong(5, 25L * attempt)); // jitter avoids lock-step retries
            }
        }
    }

    private IngestResult fail(long txId, String packetHash, String reason) {
        ledger.markFailed(txId, reason);
        return IngestResult.invalid(packetHash, txId, reason);
    }

    /** What the bridge node is told. */
    public enum Outcome {
        /** Money moved. */
        SETTLED,
        /** Valid packet, refused by a business rule (see reason). Do not retry. */
        REJECTED,
        /** Already processed. Do not retry. */
        DUPLICATE_DROPPED,
        /** Tampered, malformed or stale (see reason). Do not retry. */
        INVALID,
        /** Temporary server problem. Safe to retry later. */
        ERROR
    }

    public record IngestResult(Outcome outcome, String packetHash, String reason, Long transactionId) {
        static IngestResult settled(String hash, long txId) {
            return new IngestResult(Outcome.SETTLED, hash, null, txId);
        }
        static IngestResult rejected(String hash, long txId, String reason) {
            return new IngestResult(Outcome.REJECTED, hash, reason, txId);
        }
        static IngestResult duplicate(String hash) {
            return new IngestResult(Outcome.DUPLICATE_DROPPED, hash, null, null);
        }
        static IngestResult invalid(String hash, Long txId, String reason) {
            return new IngestResult(Outcome.INVALID, hash, reason, txId);
        }
        static IngestResult error(String hash) {
            return new IngestResult(Outcome.ERROR, hash, "internal_error", null);
        }
    }
}
