package com.demo.upimesh.model;

/** Thrown when code tries to move a transaction along an edge the state machine forbids. */
public class IllegalStateTransitionException extends RuntimeException {

    public IllegalStateTransitionException(Long transactionId, TransactionStatus from, TransactionStatus to) {
        super("Transaction " + transactionId + ": illegal transition " + from + " -> " + to);
    }
}
