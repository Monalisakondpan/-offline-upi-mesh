package com.demo.upimesh.model;

import java.util.EnumSet;
import java.util.Set;

/**
 * The lifecycle of a packet once it reaches the backend.
 *
 * <pre>
 *   RECEIVED ──► DECRYPTED ──► SETTLED      money moved
 *      │             │
 *      │             ├──────► REJECTED     valid packet, but a business rule said no
 *      │             │                     (insufficient funds, unknown account, ...)
 *      │             └──────► FAILED       decrypted but unusable (stale / replayed)
 *      └──────────────────► FAILED         could not be decrypted or parsed (tampered/junk)
 * </pre>
 *
 * SETTLED, REJECTED and FAILED are final: nothing may leave them. The rules live
 * here, in one place, and {@link Transaction#transitionTo} enforces them.
 */
public enum TransactionStatus {
    RECEIVED,
    DECRYPTED,
    SETTLED,
    REJECTED,
    FAILED;

    public Set<TransactionStatus> allowedNext() {
        return switch (this) {
            case RECEIVED -> EnumSet.of(DECRYPTED, FAILED);
            case DECRYPTED -> EnumSet.of(SETTLED, REJECTED, FAILED);
            case SETTLED, REJECTED, FAILED -> EnumSet.noneOf(TransactionStatus.class);
        };
    }

    public boolean canTransitionTo(TransactionStatus next) {
        return allowedNext().contains(next);
    }

    public boolean isFinal() {
        return allowedNext().isEmpty();
    }
}
