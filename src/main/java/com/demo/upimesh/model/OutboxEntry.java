package com.demo.upimesh.model;

import jakarta.persistence.*;

import java.time.Instant;

/**
 * A payment accepted from a bridge but not yet settled (transactional outbox).
 * Written in the same database transaction as the RECEIVED {@link Transaction},
 * so a crash can never leave a recorded payment that nobody will process.
 */
@Entity
@Table(name = "settlement_outbox")
public class OutboxEntry {

    @Id
    private Long transactionId;

    @Column(nullable = false, columnDefinition = "TEXT")
    private String ciphertext;

    @Column(nullable = false)
    private Instant createdAt;

    private Instant publishedAt;

    @Column(nullable = false)
    private int publishCount;

    protected OutboxEntry() {}

    public OutboxEntry(long transactionId, String ciphertext) {
        this.transactionId = transactionId;
        this.ciphertext = ciphertext;
        this.createdAt = Instant.now();
    }

    public Long getTransactionId() { return transactionId; }
    public String getCiphertext() { return ciphertext; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getPublishedAt() { return publishedAt; }
    public int getPublishCount() { return publishCount; }
}
