package com.demo.upimesh;

import com.demo.upimesh.model.AccountRepository;
import com.demo.upimesh.model.AccountView;
import com.demo.upimesh.service.AccountService;
import com.demo.upimesh.service.BridgeIngestionService;
import com.demo.upimesh.service.BridgeIngestionService.IngestResult;
import com.demo.upimesh.service.BridgeIngestionService.Outcome;
import com.demo.upimesh.service.DemoService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cache.CacheManager;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("test")
class PinAndCacheTest {

    @Autowired private BridgeIngestionService bridge;
    @Autowired private DemoService demo;
    @Autowired private AccountService accountService;
    @Autowired private AccountRepository accounts;
    @Autowired private CacheManager cacheManager;

    /** Wrong PIN is refused; three in a row lock the PIN until an admin unlocks it. */
    @Test
    void wrongPinsLockTheAccountUntilAdminUnlocks() throws Exception {
        BigDecimal before = balance("bob@demo");

        assertEquals("invalid_pin", pay("bob@demo", "9999").reason());
        assertEquals("invalid_pin", pay("bob@demo", "0000").reason());
        IngestResult third = pay("bob@demo", "1111");
        assertEquals(Outcome.REJECTED, third.outcome());
        assertEquals("invalid_pin_now_locked", third.reason());

        // Even the correct PIN is refused while locked.
        assertEquals("pin_locked", pay("bob@demo", "1234").reason());
        assertEquals(before, balance("bob@demo"), "no money may move");

        accountService.unlockPin("bob@demo");
        assertEquals(Outcome.SETTLED, pay("bob@demo", "1234").outcome());
        assertEquals(0, accounts.findById("bob@demo").orElseThrow().getPinFailedAttempts());
    }

    @Test
    void correctPinResetsTheWrongAttemptCounter() throws Exception {
        assertEquals("invalid_pin", pay("dave@demo", "9999").reason());
        assertEquals(1, accounts.findById("dave@demo").orElseThrow().getPinFailedAttempts());
        assertEquals(Outcome.SETTLED, pay("dave@demo", "1234").outcome());
        assertEquals(0, accounts.findById("dave@demo").orElseThrow().getPinFailedAttempts());
    }

    /** Balance reads are cached, and a settlement evicts both parties once it commits. */
    @Test
    void settlementEvictsCachedBalances() throws Exception {
        var cache = cacheManager.getCache(AccountService.CACHE);
        AccountView carolBefore = accountService.get("carol@demo");
        accountService.get("alice@demo");
        assertNotNull(cache.get("carol@demo"), "first read fills the cache");
        assertNotNull(cache.get("alice@demo"));

        IngestResult r = bridge.ingest(demo.createPacket("carol@demo", "alice@demo",
                new BigDecimal("1.00"), "1234", 5), "bridge-cache", 1);
        assertEquals(Outcome.SETTLED, r.outcome());

        assertNull(cache.get("carol@demo"), "sender evicted after commit");
        assertNull(cache.get("alice@demo"), "receiver evicted after commit");
        assertEquals(carolBefore.balance().subtract(BigDecimal.ONE), accountService.get("carol@demo").balance());
    }

    private IngestResult pay(String from, String pin) throws Exception {
        return bridge.ingest(demo.createPacket(from, "carol@demo", new BigDecimal("1.00"), pin, 5), "bridge-pin", 1);
    }

    private BigDecimal balance(String vpa) {
        return accounts.findById(vpa).orElseThrow().getBalance();
    }
}
