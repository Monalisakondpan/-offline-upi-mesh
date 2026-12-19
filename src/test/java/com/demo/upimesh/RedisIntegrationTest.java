package com.demo.upimesh;

import com.demo.upimesh.model.MeshPacket;
import com.demo.upimesh.security.TokenDenylist;
import com.demo.upimesh.security.ratelimit.RateLimiter;
import com.demo.upimesh.security.ratelimit.RateLimiter.Limit;
import com.demo.upimesh.service.AccountService;
import com.demo.upimesh.service.BridgeIngestionService;
import com.demo.upimesh.service.BridgeIngestionService.Outcome;
import com.demo.upimesh.service.DemoService;
import com.demo.upimesh.service.IdempotencyService;
import com.demo.upimesh.service.RedisIdempotencyService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The same features against a real Redis 7, started in a throwaway Docker
 * container by Testcontainers. Skipped automatically when Docker is not running.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(properties = {"upi.mesh.store=redis", "spring.cache.type=redis"})
@ActiveProfiles("test")
class RedisIntegrationTest {

    @Container
    @ServiceConnection
    static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:8.12-alpine")).withExposedPorts(6379);

    @Autowired private IdempotencyService idempotency;
    @Autowired private RateLimiter rateLimiter;
    @Autowired private TokenDenylist denylist;
    @Autowired private StringRedisTemplate redis;
    @Autowired private AccountService accountService;
    @Autowired private BridgeIngestionService bridge;
    @Autowired private DemoService demo;

    @Test
    void redisImplementationsAreTheOnesInUse() {
        assertInstanceOf(RedisIdempotencyService.class, idempotency);
    }

    @Test
    void idempotencyClaimIsSetNxWithExpiry() {
        assertTrue(idempotency.claim("hash-1"));
        assertFalse(idempotency.claim("hash-1"));
        Long ttl = redis.getExpire("upi:idem:hash-1");
        assertTrue(ttl != null && ttl > 0, "claims must expire on their own");

        idempotency.release("hash-1");
        assertTrue(idempotency.claim("hash-1"), "released claims can be taken again");
    }

    /** The headline guarantee, now shared through Redis: 3 bridges, 1 settlement. */
    @Test
    void threeBridgesAtOnceSettleExactlyOnceThroughRedis() throws Exception {
        MeshPacket packet = demo.createPacket("alice@demo", "bob@demo", new BigDecimal("7.00"), "1234", 5);
        ExecutorService pool = Executors.newFixedThreadPool(3);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Outcome>> results = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            String node = "redis-bridge-" + i;
            results.add(pool.submit(() -> {
                start.await();
                return bridge.ingest(packet, node, 2).outcome();
            }));
        }
        start.countDown();
        List<Outcome> outcomes = new ArrayList<>();
        for (Future<Outcome> f : results) outcomes.add(f.get(10, TimeUnit.SECONDS));
        pool.shutdown();

        assertEquals(1, outcomes.stream().filter(o -> o == Outcome.SETTLED).count(), outcomes.toString());
        assertEquals(2, outcomes.stream().filter(o -> o == Outcome.DUPLICATE_DROPPED).count(), outcomes.toString());
    }

    @Test
    void tokenBucketAllowsCapacityThenRefuses() {
        Limit threePerMinute = Limit.perMinute(3);
        String key = "test:" + Instant.now().toEpochMilli();
        for (int i = 0; i < 3; i++) {
            assertTrue(rateLimiter.tryConsume(key, threePerMinute).allowed(), "request " + (i + 1));
        }
        RateLimiter.Decision fourth = rateLimiter.tryConsume(key, threePerMinute);
        assertFalse(fourth.allowed());
        // One token refills every 20 s at 3/minute.
        assertTrue(fourth.retryAfterMillis() > 0 && fourth.retryAfterMillis() <= 20_000,
                "retry after " + fourth.retryAfterMillis() + " ms");
    }

    @Test
    void revokedTokenEntryExpiresWithTheToken() {
        denylist.revoke("jti-123", Instant.now().plus(Duration.ofMinutes(10)));
        assertTrue(denylist.isRevoked("jti-123"));
        assertFalse(denylist.isRevoked("jti-other"));
        Long ttl = redis.getExpire("upi:jwt:revoked:jti-123");
        assertTrue(ttl != null && ttl > 0 && ttl <= 600);
    }

    @Test
    void accountCacheIsStoredInRedisAsJson() {
        accountService.get("dave@demo");
        String cached = redis.opsForValue().get("upi:cache:accounts::dave@demo");
        assertNotNull(cached, "cache entry should be in Redis");
        assertTrue(cached.contains("\"vpa\":\"dave@demo\""), cached);
        assertFalse(cached.contains("pinHash"), "the PIN hash must never be cached");
    }
}
