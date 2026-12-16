package com.demo.upimesh.service;

import com.demo.upimesh.crypto.HybridCryptoService;
import com.demo.upimesh.events.PaymentEvent;
import com.demo.upimesh.events.PaymentEventPublisher;
import com.demo.upimesh.model.MeshPacket;
import com.demo.upimesh.model.PaymentInstruction;
import com.demo.upimesh.model.Transaction;
import com.demo.upimesh.model.TransactionStatus;
import com.demo.upimesh.observability.PaymentMetrics;
import com.demo.upimesh.queue.SettlementPublisher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;

/**
 * The server-side pipeline for one packet delivered by a bridge node.
 *
 * <h2>Queue mode (upi.ingest.mode=async, the default)</h2>
 * <pre>
 *  HTTP request from the bridge (fast, a few ms):
 *   1. hash the ciphertext (SHA-256)
 *   2. claim the hash in the idempotency cache (Redis)     taken     -> DUPLICATE_DROPPED
 *   3. ONE db transaction: RECEIVED row + outbox entry      exists    -> DUPLICATE_DROPPED
 *   4. publish "settle tx N" to RabbitMQ, answer ACCEPTED (202)
 *
 *  SettlementWorker, in the background (slow: RSA + BCrypt, ~70 ms):
 *   5. decrypt                                              fails     -> FAILED
 *   6. validate the decrypted fields                        malformed -> FAILED
 *   7. mark DECRYPTED, check freshness                      too old   -> FAILED
 *   8. settle                                               SETTLED or REJECTED
 *   9. announce the result (WebSocket push to sender, receiver, admins)
 * </pre>
 * The bridge is a stranger's phone: it only needs a receipt, not the result.
 * A burst of uploads is absorbed by the queue instead of tying up web threads,
 * and the number of workers caps the load on the database.
 *
 * <h2>Sync mode (upi.ingest.mode=sync; tests and single-JVM runs)</h2>
 * Steps 1-9 in the HTTP request; the bridge gets the final outcome. If something
 * unexpected breaks, the cache claim is released and ERROR is returned, so a
 * later delivery of the same packet resumes from the last saved state.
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
    private final PaymentMetrics metrics;
    private final PaymentEventPublisher events;
    private final ObjectProvider<SettlementPublisher> queue;
    private final boolean async;
    private final long maxAgeSeconds;

    public BridgeIngestionService(HybridCryptoService crypto,
                                  IdempotencyService idempotency,
                                  LedgerService ledger,
                                  SettlementService settlement,
                                  PaymentMetrics metrics,
                                  PaymentEventPublisher events,
                                  ObjectProvider<SettlementPublisher> queue,
                                  @Value("${upi.ingest.mode:async}") String mode,
                                  @Value("${upi.mesh.packet-max-age-seconds:86400}") long maxAgeSeconds) {
        this.crypto = crypto;
        this.idempotency = idempotency;
        this.ledger = ledger;
        this.settlement = settlement;
        this.metrics = metrics;
        this.events = events;
        this.queue = queue;
        this.async = "async".equalsIgnoreCase(mode);
        this.maxAgeSeconds = maxAgeSeconds;
    }

    public boolean isAsync() {
        return async;
    }

    /** Handles one upload from a bridge and records its outcome and duration as metrics. */
    public IngestResult ingest(MeshPacket packet, String bridgeNodeId, int hopCount) {
        long start = System.nanoTime();
        IngestResult result = async ? accept(packet, bridgeNodeId, hopCount) : processNow(packet, bridgeNodeId, hopCount);
        metrics.ingested(result.outcome().name(), result.reason(), Duration.ofNanos(System.nanoTime() - start));
        return result;
    }

    // ------------------------------------------------------------------ queue mode

    private IngestResult accept(MeshPacket packet, String bridgeNodeId, int hopCount) {
        if (packet == null || packet.getCiphertext() == null || packet.getCiphertext().isBlank()) {
            return IngestResult.invalid(null, null, "missing_ciphertext");
        }
        String packetHash = crypto.hashCiphertext(packet.getCiphertext());
        String shortHash = shortHash(packetHash);

        if (!idempotency.claim(packetHash)) {
            log.info("DUPLICATE packet {} from bridge {} (cache), dropped", shortHash, bridgeNodeId);
            return IngestResult.duplicate(packetHash);
        }

        long txId;
        try {
            Optional<Long> accepted;
            try {
                accepted = ledger.acceptWithOutbox(packetHash, bridgeNodeId, hopCount, packet.getCiphertext());
            } catch (DataIntegrityViolationException raceWithAnotherInstance) {
                accepted = Optional.empty();
            }
            if (accepted.isEmpty()) {
                log.info("DUPLICATE packet {} from bridge {} (already in ledger), dropped", shortHash, bridgeNodeId);
                return IngestResult.duplicate(packetHash);
            }
            txId = accepted.get();
        } catch (Exception e) {
            idempotency.release(packetHash);
            log.error("Could not accept packet {} from bridge {}; claim released for retry", shortHash, bridgeNodeId, e);
            return IngestResult.error(packetHash);
        }

        // The payment is safely recorded. Publishing is an optimisation: if it
        // fails, OutboxRelayJob publishes it within seconds.
        try {
            queue.getObject().publish(txId);
        } catch (Exception e) {
            log.warn("Queue unavailable for tx {} ({}); the outbox relay will publish it", txId, e.getMessage());
        }
        log.info("ACCEPTED packet {} as tx {} from bridge {} (hops={})", shortHash, txId, bridgeNodeId, hopCount);
        return IngestResult.accepted(packetHash, txId);
    }

    /**
     * Called by SettlementWorker for each queue message. Safe to call more than
     * once for the same transaction (at-least-once delivery).
     *
     * @throws AmqpRejectAndDontRequeueException for a message that can never
     *         succeed (unknown transaction): straight to the dead-letter queue
     * @throws RuntimeException for temporary problems: the message is retried
     */
    public void processAccepted(long txId) {
        long start = System.nanoTime();
        Transaction tx = ledger.entity(txId).orElseThrow(() ->
                new AmqpRejectAndDontRequeueException("Unknown transaction " + txId));
        if (tx.getStatus().isFinal()) {
            log.info("tx {} already {}; duplicate message ignored", txId, tx.getStatus());
            return;
        }
        String ciphertext = ledger.ciphertextOf(txId).orElseThrow(() ->
                new AmqpRejectAndDontRequeueException("No outbox entry for unfinished tx " + txId));

        IngestResult result;
        try {
            result = decryptAndSettle(txId, tx.getPacketHash(), ciphertext);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while settling tx " + txId, e);
        }
        metrics.ingested(result.outcome().name(), result.reason(), Duration.ofNanos(System.nanoTime() - start));
    }

    // ------------------------------------------------------------------ sync mode

    private IngestResult processNow(MeshPacket packet, String bridgeNodeId, int hopCount) {
        if (packet == null || packet.getCiphertext() == null || packet.getCiphertext().isBlank()) {
            return IngestResult.invalid(null, null, "missing_ciphertext");
        }
        String packetHash = crypto.hashCiphertext(packet.getCiphertext());
        String shortHash = shortHash(packetHash);

        // ---- Fast duplicate gate (Redis SET NX; shared by all instances) ----
        if (!idempotency.claim(packetHash)) {
            log.info("DUPLICATE packet {} from bridge {} (cache), dropped", shortHash, bridgeNodeId);
            return IngestResult.duplicate(packetHash);
        }

        try {
            // ---- Durable duplicate gate + RECEIVED row ----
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
            return decryptAndSettle(opened.get(), packetHash, packet.getCiphertext());

        } catch (Exception e) {
            // Not the packet's fault: let a later delivery of it try again.
            idempotency.release(packetHash);
            log.error("Ingestion error for packet {} from bridge {}; claim released for retry",
                    shortHash, bridgeNodeId, e);
            return IngestResult.error(packetHash);
        }
    }

    // ------------------------------------------------------------------ shared steps

    /** Decrypt, validate, check freshness, settle, announce. Throws on temporary problems. */
    private IngestResult decryptAndSettle(long txId, String packetHash, String ciphertext) throws InterruptedException {
        String shortHash = shortHash(packetHash);

        // ---- Decrypt (also verifies the AES-GCM tag: any tampering fails here) ----
        PaymentInstruction instruction;
        try {
            instruction = crypto.decrypt(ciphertext);
        } catch (Exception e) {
            log.warn("Decryption failed for packet {} (tx {}): {}", shortHash, txId, e.getMessage());
            return fail(txId, packetHash, "decryption_failed");
        }

        // ---- Structural validation ----
        Optional<String> malformed = PaymentInstructionValidator.problem(instruction);
        if (malformed.isPresent()) {
            log.warn("Malformed instruction in packet {} (tx {}): {}", shortHash, txId, malformed.get());
            return fail(txId, packetHash, malformed.get());
        }
        ledger.markDecrypted(txId, instruction);

        // ---- Freshness (replay protection; signedAt is inside the encrypted payload) ----
        long ageSeconds = (Instant.now().toEpochMilli() - instruction.getSignedAt()) / 1000;
        if (ageSeconds > maxAgeSeconds) {
            log.warn("Packet {} (tx {}) too old ({}s), rejected", shortHash, txId, ageSeconds);
            return fail(txId, packetHash, "stale_packet");
        }
        if (ageSeconds < -MAX_CLOCK_SKEW_SECONDS) {
            return fail(txId, packetHash, "future_dated");
        }

        // ---- Settle ----
        Transaction tx = settleWithRetry(txId, instruction.getPinHash(), shortHash);
        announce(tx);
        if (tx.getStatus() == TransactionStatus.SETTLED) {
            metrics.settled(tx.getAmount());
            return IngestResult.settled(packetHash, txId);
        }
        if ("invalid_pin_now_locked".equals(tx.getFailureReason())) {
            metrics.pinLocked();
        }
        return IngestResult.rejected(packetHash, txId, tx.getFailureReason());
    }

    /**
     * SettlementService locks the account rows, so concurrent payments normally
     * just wait. A lock can still time out, the database can pick a deadlock
     * victim, or the @Version check can fire: all are ConcurrencyFailureExceptions,
     * i.e. a race, not a bug. Run the settlement again on fresh data (each attempt
     * is its own database transaction); give up after a few tries.
     */
    private Transaction settleWithRetry(long txId, String pinHash, String shortHash) throws InterruptedException {
        for (int attempt = 1; ; attempt++) {
            try {
                return settlement.settle(txId, pinHash);
            } catch (ConcurrencyFailureException conflict) {
                if (attempt >= MAX_SETTLE_ATTEMPTS) {
                    throw conflict;
                }
                log.info("Concurrent update while settling packet {} (attempt {}), retrying", shortHash, attempt);
                metrics.settlementRetried();
                Thread.sleep(ThreadLocalRandom.current().nextLong(5, 25L * attempt)); // jitter avoids lock-step retries
            }
        }
    }

    private IngestResult fail(long txId, String packetHash, String reason) {
        ledger.markFailed(txId, reason);
        ledger.entity(txId).ifPresent(this::announce);
        return IngestResult.invalid(packetHash, txId, reason);
    }

    private void announce(Transaction tx) {
        if (tx.getStatus().isFinal()) {
            if (tx.getCompletedAt() != null) {
                metrics.settlementLag(Duration.between(tx.getReceivedAt(), tx.getCompletedAt()));
            }
            events.publish(PaymentEvent.of(tx));
        }
    }

    private static String shortHash(String packetHash) {
        return packetHash.substring(0, 12) + "...";
    }

    /** What the bridge node is told. */
    public enum Outcome {
        /** Queue mode: recorded and queued for settlement. Do not retry. */
        ACCEPTED,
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
        static IngestResult accepted(String hash, long txId) {
            return new IngestResult(Outcome.ACCEPTED, hash, null, txId);
        }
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
