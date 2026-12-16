package com.demo.upimesh.security;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Component
@ConditionalOnProperty(name = "upi.mesh.store", havingValue = "memory", matchIfMissing = true)
public class InMemoryTokenDenylist implements TokenDenylist {

    private final Map<String, Instant> revoked = new ConcurrentHashMap<>();

    @Override
    public void revoke(String tokenId, Instant expiresAt) {
        revoked.entrySet().removeIf(e -> e.getValue().isBefore(Instant.now()));
        revoked.put(tokenId, expiresAt);
    }

    @Override
    public boolean isRevoked(String tokenId) {
        Instant until = revoked.get(tokenId);
        return until != null && until.isAfter(Instant.now());
    }
}
