package com.demo.upimesh;

import com.demo.upimesh.model.MeshPacket;
import com.demo.upimesh.service.BridgeIngestionService;
import com.demo.upimesh.service.DemoService;
import com.demo.upimesh.service.IdempotencyService;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.junit.jupiter.api.Assertions.*;

/** The business metrics move when payments flow, and Prometheus can scrape them. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "management.server.port=0")
@AutoConfigureObservability
@ActiveProfiles("test")
class MetricsTest {

    @Autowired private MeterRegistry registry;
    @Autowired private BridgeIngestionService bridge;
    @Autowired private DemoService demo;
    @Autowired private IdempotencyService idempotency;
    @LocalManagementPort private int managementPort;

    @BeforeEach
    void clear() {
        idempotency.clear();
    }

    private double ingested(String outcome) {
        return registry.find("upi.ingest").tag("outcome", outcome).counters()
                .stream().mapToDouble(c -> c.count()).sum();
    }

    @Test
    void settledDuplicateAndInvalidAreCounted() throws Exception {
        double settled = ingested("SETTLED"), dup = ingested("DUPLICATE_DROPPED"), invalid = ingested("INVALID");
        double rupees = registry.get("upi.settled.amount").counter().count();

        MeshPacket p = demo.createPacket("carol@demo", "dave@demo", new BigDecimal("3.00"), "1234", 5);
        bridge.ingest(p, "m-1", 1);
        bridge.ingest(p, "m-2", 1);
        MeshPacket tampered = demo.createPacket("carol@demo", "dave@demo", new BigDecimal("3.00"), "1234", 5);
        char[] chars = tampered.getCiphertext().toCharArray();
        chars[chars.length / 2] = chars[chars.length / 2] == 'A' ? 'B' : 'A';
        tampered.setCiphertext(new String(chars));
        bridge.ingest(tampered, "m-3", 1);

        assertEquals(settled + 1, ingested("SETTLED"));
        assertEquals(dup + 1, ingested("DUPLICATE_DROPPED"));
        assertEquals(invalid + 1, ingested("INVALID"));
        assertEquals(rupees + 3.0, registry.get("upi.settled.amount").counter().count(), 1e-9);
        assertTrue(registry.get("upi.ingest.duration").timers().stream().anyMatch(t -> t.count() > 0));
    }

    @Test
    void prometheusEndpointIsPublicAndHasBusinessMetrics() throws Exception {
        bridge.ingest(demo.createPacket("bob@demo", "carol@demo", new BigDecimal("1.00"), "1234", 5), "m-4", 1);

        HttpResponse<String> res = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + "/actuator/prometheus")).build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(200, res.statusCode());
        assertTrue(res.body().contains("upi_ingest_total{"), "ingest counter exported");
        assertTrue(res.body().contains("upi_settled_amount_rupees_total"), "amount counter exported");
        assertTrue(res.body().contains("upi_payments_abandoned_total"), "sweeper counter exported");
        assertTrue(res.body().contains("application=\"upi-mesh\""), "common tag applied");
    }
}
