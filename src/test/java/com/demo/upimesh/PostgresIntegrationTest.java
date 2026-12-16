package com.demo.upimesh;

import com.demo.upimesh.model.AccountRepository;
import com.demo.upimesh.model.MeshPacket;
import com.demo.upimesh.model.TransactionStatus;
import com.demo.upimesh.service.BridgeIngestionService;
import com.demo.upimesh.service.BridgeIngestionService.IngestResult;
import com.demo.upimesh.service.BridgeIngestionService.Outcome;
import com.demo.upimesh.service.DemoService;
import com.demo.upimesh.service.LedgerService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Runs the Flyway migrations and a payment against the same PostgreSQL 17
 * image that docker-compose uses, so anything H2 tolerates but Postgres
 * rejects (SQL dialect, constraints, index definitions) fails here.
 * Skipped automatically when Docker is not running.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest
@ActiveProfiles("test")
class PostgresIntegrationTest {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:pg17").asCompatibleSubstituteFor("postgres"));

    @Autowired private JdbcTemplate jdbc;
    @Autowired private BridgeIngestionService bridge;
    @Autowired private DemoService demo;
    @Autowired private LedgerService ledger;
    @Autowired private AccountRepository accounts;

    @Test
    void runsOnRealPostgres() {
        String version = jdbc.queryForObject("select version()", String.class);
        assertTrue(version.startsWith("PostgreSQL 17"), version);
    }

    @Test
    void allMigrationsApplied() {
        Integer applied = jdbc.queryForObject(
                "select count(*) from flyway_schema_history where success", Integer.class);
        assertTrue(applied >= 7, "expected V1..V7, got " + applied);
    }

    @Test
    void indexesFromV4Exist() {
        List<String> indexes = jdbc.queryForList(
                "select indexname from pg_indexes where tablename = 'transactions'", String.class);
        assertTrue(indexes.containsAll(List.of(
                "idx_tx_sender_received", "idx_tx_receiver_received", "idx_tx_status_received")), indexes.toString());
    }

    @Test
    void statusCheckConstraintRejectsUnknownStatus() {
        assertThrows(Exception.class, () -> jdbc.update(
                "insert into transactions (packet_hash, status, received_at) values ('x', 'BOGUS', now())"));
    }

    @Test
    void paymentSettlesAndDuplicateIsDroppedOnPostgres() throws Exception {
        BigDecimal aliceBefore = accounts.findById("alice@demo").orElseThrow().getBalance();
        MeshPacket packet = demo.createPacket("alice@demo", "bob@demo", new BigDecimal("12.50"), "1234", 5);

        IngestResult first = bridge.ingest(packet, "pg-bridge-1", 3);
        IngestResult second = bridge.ingest(packet, "pg-bridge-2", 4);

        assertEquals(Outcome.SETTLED, first.outcome());
        assertEquals(Outcome.DUPLICATE_DROPPED, second.outcome());
        assertEquals(TransactionStatus.SETTLED, ledger.find(first.transactionId()).orElseThrow().status());
        assertEquals(0, aliceBefore.subtract(new BigDecimal("12.50"))
                .compareTo(accounts.findById("alice@demo").orElseThrow().getBalance()));
    }

    /**
     * The load-test scenario that broke optimistic locking: many payments at
     * once on only four accounts, in both directions (A->B and B->A, so a
     * careless lock order would deadlock). Every payment must settle, and the
     * total money in the system must not change.
     */
    @Test
    void hotAccountsUnderConcurrencyAllSettleWithoutDeadlock() throws Exception {
        String[] vpas = {"alice@demo", "bob@demo", "carol@demo", "dave@demo"};
        BigDecimal totalBefore = total();
        List<MeshPacket> packets = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            String from = vpas[i % 4];
            String to = vpas[(i % 2 == 0) ? (i + 1) % 4 : (i + 3) % 4];   // alternate directions
            packets.add(demo.createPacket(from, to, new BigDecimal("1.00"), "1234", 5));
        }

        ExecutorService pool = Executors.newFixedThreadPool(16);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Outcome>> results = new ArrayList<>();
        for (int i = 0; i < packets.size(); i++) {
            MeshPacket p = packets.get(i);
            String bridgeId = "hot-" + i;
            results.add(pool.submit(() -> { go.await(); return bridge.ingest(p, bridgeId, 1).outcome(); }));
        }
        go.countDown();
        pool.shutdown();
        assertTrue(pool.awaitTermination(60, TimeUnit.SECONDS));

        for (Future<Outcome> r : results) {
            assertEquals(Outcome.SETTLED, r.get());
        }
        assertEquals(0, totalBefore.compareTo(total()), "money is neither created nor destroyed");
    }

    private BigDecimal total() {
        return jdbc.queryForObject("select sum(balance) from accounts", BigDecimal.class);
    }
}
