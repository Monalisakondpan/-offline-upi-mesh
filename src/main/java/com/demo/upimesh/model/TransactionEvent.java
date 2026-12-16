package com.demo.upimesh.model;

import jakarta.persistence.*;

import java.time.Instant;

/**
 * One state change of a {@link Transaction}. Append-only: created by
 * {@link Transaction#transitionTo} and never modified afterwards.
 */
@Entity
@Table(name = "transaction_events")
public class TransactionEvent {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Enumerated(EnumType.STRING)
    @Column(length = 16)
    private TransactionStatus fromStatus; // null for the very first event

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private TransactionStatus toStatus;

    @Column(length = 100)
    private String reason;

    @Column(nullable = false)
    private Instant occurredAt;

    protected TransactionEvent() {} // for JPA

    TransactionEvent(TransactionStatus fromStatus, TransactionStatus toStatus, String reason, Instant occurredAt) {
        this.fromStatus = fromStatus;
        this.toStatus = toStatus;
        this.reason = reason;
        this.occurredAt = occurredAt;
    }

    public Long getId() { return id; }
    public TransactionStatus getFromStatus() { return fromStatus; }
    public TransactionStatus getToStatus() { return toStatus; }
    public String getReason() { return reason; }
    public Instant getOccurredAt() { return occurredAt; }
}
