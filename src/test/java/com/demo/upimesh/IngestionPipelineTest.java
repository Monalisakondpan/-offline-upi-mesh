package com.demo.upimesh;

import com.demo.upimesh.crypto.HybridCryptoService;
import com.demo.upimesh.model.AccountRepository;
import com.demo.upimesh.model.MeshPacket;
import com.demo.upimesh.model.PaymentInstruction;
import com.demo.upimesh.model.TransactionStatus;
import com.demo.upimesh.model.TransactionView;
import com.demo.upimesh.service.BridgeIngestionService;
import com.demo.upimesh.service.BridgeIngestionService.IngestResult;
import com.demo.upimesh.service.BridgeIngestionService.Outcome;
import com.demo.upimesh.service.DemoService;
import com.demo.upimesh.service.IdempotencyService;
import com.demo.upimesh.service.LedgerService;
import com.demo.upimesh.service.SettlementService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static com.demo.upimesh.model.TransactionStatus.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;

/**
 * End-to-end tests of the ingestion pipeline against the real Flyway schema
 * (H2 in PostgreSQL mode).
 */
@SpringBootTest
@ActiveProfiles("test")
class IngestionPipelineTest {

    @Autowired private BridgeIngestionService bridge;
    @Autowired private DemoService demo;
    @Autowired private IdempotencyService idempotency;
    @Autowired private LedgerService ledger;
    @Autowired private AccountRepository accounts;
    @MockitoSpyBean private SettlementService settlement;

    /** What the sender's phone puts in the packet for PIN 1234 (all demo accounts). */
    static final String PIN_1234 = HybridCryptoService.sha256Hex("1234".getBytes(StandardCharsets.UTF_8));

    @BeforeEach
    void clearCache() {
        idempotency.clear();
    }

    @Test
    void settledPaymentHasFullHistory() throws Exception {
        IngestResult r = bridge.ingest(packet("alice@demo", "carol@demo", "25.00"), "bridge-a", 2);

        assertEquals(Outcome.SETTLED, r.outcome());
        TransactionView tx = ledger.find(r.transactionId()).orElseThrow();
        assertEquals(SETTLED, tx.status());
        assertEquals(List.of(RECEIVED, DECRYPTED, SETTLED), statuses(tx));
        assertNotNull(tx.completedAt());
    }

    /** Bug fix: an insufficient-funds payment used to be reported to the bridge as SETTLED. */
    @Test
    void insufficientFundsIsReportedAsRejected() throws Exception {
        BigDecimal daveBefore = balance("dave@demo");
        String tooMuch = daveBefore.add(BigDecimal.ONE).toPlainString();

        IngestResult r = bridge.ingest(packet("dave@demo", "carol@demo", tooMuch), "bridge-a", 1);

        assertEquals(Outcome.REJECTED, r.outcome());
        assertEquals("insufficient_funds", r.reason());
        assertEquals(daveBefore, balance("dave@demo"), "no money may move");
        TransactionView tx = ledger.find(r.transactionId()).orElseThrow();
        assertEquals(List.of(RECEIVED, DECRYPTED, REJECTED), statuses(tx));
    }

    @Test
    void unknownReceiverIsRejected() throws Exception {
        IngestResult r = bridge.ingest(packet("alice@demo", "nobody@demo", "10.00"), "bridge-a", 1);
        assertEquals(Outcome.REJECTED, r.outcome());
        assertEquals("unknown_receiver", r.reason());
    }

    @Test
    void amountAboveUpiLimitIsRejected() throws Exception {
        IngestResult r = bridge.ingest(packet("alice@demo", "bob@demo", "100000.01"), "bridge-a", 1);
        assertEquals(Outcome.REJECTED, r.outcome());
        assertEquals("amount_exceeds_limit", r.reason());
    }

    @Test
    void tamperedPacketIsStoredAsFailed() throws Exception {
        MeshPacket p = packet("alice@demo", "bob@demo", "10.00");
        char[] chars = p.getCiphertext().toCharArray();
        chars[chars.length / 2] = chars[chars.length / 2] == 'A' ? 'B' : 'A';
        p.setCiphertext(new String(chars));

        IngestResult r = bridge.ingest(p, "evil-bridge", 1);

        assertEquals(Outcome.INVALID, r.outcome());
        TransactionView tx = ledger.find(r.transactionId()).orElseThrow();
        assertEquals(List.of(RECEIVED, FAILED), statuses(tx));
        assertEquals("decryption_failed", tx.failureReason());
        assertNull(tx.senderVpa(), "nothing from a tampered packet may be trusted or stored");
    }

    @Test
    void stalePacketIsFailedAfterDecryption() throws Exception {
        long twoDaysAgo = Instant.now().minus(Duration.ofDays(2)).toEpochMilli();
        MeshPacket p = demo.createPacket(new PaymentInstruction("alice@demo", "bob@demo",
                new BigDecimal("10.00"), PIN_1234, UUID.randomUUID().toString(), twoDaysAgo), 5);

        IngestResult r = bridge.ingest(p, "bridge-a", 1);

        assertEquals(Outcome.INVALID, r.outcome());
        assertEquals("stale_packet", r.reason());
        TransactionView tx = ledger.find(r.transactionId()).orElseThrow();
        assertEquals(List.of(RECEIVED, DECRYPTED, FAILED), statuses(tx));
    }

    @Test
    void malformedVpaIsFailedBeforeAnythingIsStored() throws Exception {
        MeshPacket p = demo.createPacket(new PaymentInstruction("<script>alert(1)</script>", "bob@demo",
                new BigDecimal("10.00"), PIN_1234, UUID.randomUUID().toString(), System.currentTimeMillis()), 5);

        IngestResult r = bridge.ingest(p, "bridge-a", 1);

        assertEquals(Outcome.INVALID, r.outcome());
        assertEquals("malformed_sender_vpa", r.reason());
        assertNull(ledger.find(r.transactionId()).orElseThrow().senderVpa());
    }

    /** The database remembers settled packets even when the in-memory cache is wiped (e.g. a restart). */
    @Test
    void replayAfterCacheLossIsStillDropped() throws Exception {
        MeshPacket p = packet("alice@demo", "bob@demo", "40.00");
        BigDecimal aliceBefore = balance("alice@demo");

        assertEquals(Outcome.SETTLED, bridge.ingest(p, "bridge-a", 1).outcome());
        idempotency.clear(); // simulate a server restart
        assertEquals(Outcome.DUPLICATE_DROPPED, bridge.ingest(p, "bridge-b", 1).outcome());

        assertEquals(aliceBefore.subtract(new BigDecimal("40.00")), balance("alice@demo"),
                "debited exactly once");
    }

    /**
     * Bug fix: a temporary failure used to leave the packet marked as "seen",
     * so a retry of a perfectly good payment was dropped as a duplicate.
     */
    @Test
    void temporaryFailureCanBeRetried() throws Exception {
        doThrow(new TransientDataAccessResourceException("database briefly unavailable"))
                .doCallRealMethod()
                .when(settlement).settle(anyLong(), any());
        MeshPacket p = packet("carol@demo", "bob@demo", "15.00");
        BigDecimal carolBefore = balance("carol@demo");

        IngestResult first = bridge.ingest(p, "bridge-a", 1);
        assertEquals(Outcome.ERROR, first.outcome());
        assertEquals(carolBefore, balance("carol@demo"));

        IngestResult retry = bridge.ingest(p, "bridge-b", 1);
        assertEquals(Outcome.SETTLED, retry.outcome());
        assertEquals(carolBefore.subtract(new BigDecimal("15.00")), balance("carol@demo"));

        // The retry resumed the same ledger row instead of creating a second one.
        TransactionView tx = ledger.find(retry.transactionId()).orElseThrow();
        assertEquals(List.of(RECEIVED, DECRYPTED, SETTLED), statuses(tx));
        assertEquals("bridge-a", tx.bridgeNodeId(), "first bridge to deliver is recorded");

        doCallRealMethod().when(settlement).settle(anyLong(), any());
    }

    // ---------------------------------------------------------------- helpers

    private MeshPacket packet(String from, String to, String amount) throws Exception {
        return demo.createPacket(from, to, new BigDecimal(amount), "1234", 5);
    }

    private BigDecimal balance(String vpa) {
        return accounts.findById(vpa).orElseThrow().getBalance();
    }

    private static List<TransactionStatus> statuses(TransactionView tx) {
        return tx.history().stream().map(TransactionView.Event::to).toList();
    }
}
