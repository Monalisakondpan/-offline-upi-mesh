package com.demo.upimesh.jobs;

import com.demo.upimesh.service.BridgeIngestionService;
import com.demo.upimesh.service.DemoService;
import com.demo.upimesh.service.IdempotencyService;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("test")
class ReconciliationTest {

    @Autowired private ReconciliationService reconciliation;
    @Autowired private BridgeIngestionService bridge;
    @Autowired private DemoService demo;
    @Autowired private IdempotencyService idempotency;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private MeterRegistry registry;

    @Test
    void ledgerAgreesWithBalancesAfterPayments() throws Exception {
        idempotency.clear();
        bridge.ingest(demo.createPacket("alice@demo", "dave@demo", new BigDecimal("40.00"), "1234", 5), "r-1", 1);
        bridge.ingest(demo.createPacket("dave@demo", "bob@demo", new BigDecimal("5.50"), "1234", 5), "r-2", 1);

        ReconciliationService.Report report = reconciliation.run();

        assertEquals(0, report.mismatches(), report.details().toString());
        assertEquals(0, registry.get("upi.reconciliation.mismatches").gauge().value());
    }

    /** Someone changes a balance outside the ledger (a bug, or a manual UPDATE): caught. */
    @Test
    void moneyThatAppearsOutsideTheLedgerIsDetected() {
        jdbc.update("update accounts set balance = balance + 1000 where vpa = 'carol@demo'");
        try {
            ReconciliationService.Report report = reconciliation.run();

            assertEquals(1, report.mismatches());
            assertTrue(report.details().stream().anyMatch(c -> c.vpa().equals("carol@demo") && !c.ok()));
            assertEquals(1, registry.get("upi.reconciliation.mismatches").gauge().value());
        } finally {
            jdbc.update("update accounts set balance = balance - 1000 where vpa = 'carol@demo'");
        }
        assertEquals(0, reconciliation.run().mismatches());
    }
}
