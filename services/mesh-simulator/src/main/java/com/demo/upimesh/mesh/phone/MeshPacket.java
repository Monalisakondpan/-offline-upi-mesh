package com.demo.upimesh.mesh.phone;

/**
 * What hops between phones. Relay phones can read the outer fields (for routing
 * and dedup) but not the ciphertext, which only the bank can decrypt.
 * Same JSON shape as payment-service's MeshPacket.
 */
public record MeshPacket(String packetId, int ttl, long createdAt, String ciphertext) {

    /** The copy a neighbour receives: one hop used up. */
    public MeshPacket hopped() {
        return new MeshPacket(packetId, ttl - 1, createdAt, ciphertext);
    }
}
