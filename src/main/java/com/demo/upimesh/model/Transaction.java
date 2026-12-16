package com.demo.upimesh.model;

import jakarta.persistence.*;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Everything the backend knows about one unique packet, from the moment a
 * bridge delivers it until it reaches a final state.
 *
 * State changes only happen through {@link #transitionTo}, which enforces the
 * rules in {@link TransactionStatus} and appends a {@link TransactionEvent} to
 * the history, so every row carries its own audit trail.
 *
 * packetHash is unique in the database: the last line of defence against
 * settling the same packet twice, even if the idempotency cache is lost.
 */
@Entity
@Table(name = "transactions")
public class Transaction {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, unique = true, length = 64)
    private String packetHash;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private TransactionStatus status;

    // Payment fields: unknown (null) until the packet is decrypted.
    @Column(length = 100)
    private String senderVpa;

    @Column(length = 100)
    private String receiverVpa;

    @Column(precision = 19, scale = 2)
    private BigDecimal amount;

    private Instant signedAt;

    @Column(nullable = false)
    private Instant receivedAt;

    @Column(nullable = false)
    private Instant updatedAt;

    private Instant completedAt;

    @Column(nullable = false, length = 100)
    private String bridgeNodeId;

    @Column(nullable = false)
    private int hopCount;

    @Column(length = 100)
    private String failureReason;

    @Version // two workers can never both move the same transaction from the same state
    private Long version;

    @OneToMany(cascade = CascadeType.ALL, orphanRemoval = true)
    @JoinColumn(name = "transaction_id", nullable = false, updatable = false)
    @OrderBy("id ASC")
    private List<TransactionEvent> history = new ArrayList<>();

    protected Transaction() {} // for JPA

    /** A packet has just arrived from a bridge node. */
    public static Transaction received(String packetHash, String bridgeNodeId, int hopCount) {
        Instant now = Instant.now();
        Transaction tx = new Transaction();
        tx.packetHash = packetHash;
        tx.bridgeNodeId = bridgeNodeId;
        tx.hopCount = hopCount;
        tx.status = TransactionStatus.RECEIVED;
        tx.receivedAt = now;
        tx.updatedAt = now;
        tx.history.add(new TransactionEvent(null, TransactionStatus.RECEIVED, null, now));
        return tx;
    }

    /** Record the decrypted payment details and move RECEIVED -> DECRYPTED. */
    public void markDecrypted(PaymentInstruction instruction) {
        this.senderVpa = instruction.getSenderVpa();
        this.receiverVpa = instruction.getReceiverVpa();
        this.amount = instruction.getAmount();
        this.signedAt = Instant.ofEpochMilli(instruction.getSignedAt());
        transitionTo(TransactionStatus.DECRYPTED, null);
    }

    /**
     * The only way to change status. Throws if the move is not allowed by the
     * state machine (for example SETTLED -> REJECTED).
     */
    public void transitionTo(TransactionStatus next, String reason) {
        if (!status.canTransitionTo(next)) {
            throw new IllegalStateTransitionException(id, status, next);
        }
        Instant now = Instant.now();
        history.add(new TransactionEvent(status, next, reason, now));
        this.status = next;
        this.updatedAt = now;
        if (next.isFinal()) {
            this.completedAt = now;
        }
        if (next == TransactionStatus.REJECTED || next == TransactionStatus.FAILED) {
            this.failureReason = reason;
        }
    }

    public Long getId() { return id; }
    public String getPacketHash() { return packetHash; }
    public TransactionStatus getStatus() { return status; }
    public String getSenderVpa() { return senderVpa; }
    public String getReceiverVpa() { return receiverVpa; }
    public BigDecimal getAmount() { return amount; }
    public Instant getSignedAt() { return signedAt; }
    public Instant getReceivedAt() { return receivedAt; }
    public Instant getUpdatedAt() { return updatedAt; }
    public Instant getCompletedAt() { return completedAt; }
    public String getBridgeNodeId() { return bridgeNodeId; }
    public int getHopCount() { return hopCount; }
    public String getFailureReason() { return failureReason; }
    public Long getVersion() { return version; }
    public List<TransactionEvent> getHistory() { return Collections.unmodifiableList(history); }
}
