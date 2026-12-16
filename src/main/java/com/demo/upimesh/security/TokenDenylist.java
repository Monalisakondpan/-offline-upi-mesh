package com.demo.upimesh.security;

import java.time.Instant;

/**
 * Revoked access tokens.
 *
 * JWTs are self-contained: the server does not store them, so it cannot
 * "delete" one on logout. Instead the token's unique id (jti) is put on a
 * denylist until the moment the token would have expired anyway; after that
 * the expiry check rejects it and the entry can disappear.
 */
public interface TokenDenylist {

    void revoke(String tokenId, Instant expiresAt);

    boolean isRevoked(String tokenId);
}
