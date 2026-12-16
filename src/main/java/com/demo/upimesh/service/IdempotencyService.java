package com.demo.upimesh.service;

/**
 * The fast duplicate gate in front of the ingestion pipeline.
 *
 * Contract:
 *   - claim(hash) returns true for the first caller and false for every caller
 *     after that, within the TTL window;
 *   - it is atomic: if 100 threads (or 100 server instances) claim the same
 *     hash at the same instant, exactly one gets true.
 *
 * Implementations: {@link RedisIdempotencyService} (SET NX EX, shared by all
 * instances) and {@link InMemoryIdempotencyService} (one JVM, used by tests).
 * Selected with {@code upi.mesh.store=redis|memory}.
 *
 * The database's unique packet_hash is the durable backstop behind this cache.
 */
public interface IdempotencyService {

    /** @return true if this caller is the first to claim the hash. */
    boolean claim(String packetHash);

    /** Give a claim back after a temporary failure so a later delivery is processed. */
    void release(String packetHash);

    /** Number of hashes currently remembered (for the dashboard). */
    long size();

    /** Forget everything (demo reset button and tests). */
    void clear();
}
