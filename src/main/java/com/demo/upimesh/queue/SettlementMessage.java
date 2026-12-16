package com.demo.upimesh.queue;

/** "Please settle transaction N." Everything else is read from the database. */
public record SettlementMessage(long transactionId) {}
