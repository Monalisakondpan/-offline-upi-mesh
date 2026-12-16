package com.demo.upimesh.mesh.web;

import com.demo.upimesh.mesh.bank.BankClient;
import com.demo.upimesh.mesh.bank.BankClient.UploadResult;
import com.demo.upimesh.mesh.phone.MeshPacket;
import com.demo.upimesh.mesh.phone.PaymentInstruction;
import com.demo.upimesh.mesh.phone.PhoneCrypto;
import com.demo.upimesh.mesh.sim.MeshSimulator;
import com.demo.upimesh.mesh.sim.VirtualDevice;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * The endpoints the dashboard drives. Paths are unchanged from the monolith,
 * so the browser does not know the work moved to another service: the gateway
 * routes /api/mesh/** and /api/demo/** here.
 */
@RestController
@RequestMapping("/api")
public class MeshController {

    private final MeshSimulator mesh;
    private final PhoneCrypto crypto;
    private final BankClient bank;
    private final MeterRegistry metrics;

    public MeshController(MeshSimulator mesh, PhoneCrypto crypto, BankClient bank, MeterRegistry metrics) {
        this.mesh = mesh;
        this.crypto = crypto;
        this.bank = bank;
        this.metrics = metrics;
    }

    public record SendRequest(
            String senderVpa,                                           // optional: must be your own
            @NotBlank @Size(max = 100) String receiverVpa,
            @NotNull @DecimalMin("0.01") @Digits(integer = 17, fraction = 2) BigDecimal amount,
            @NotBlank @Pattern(regexp = "\\d{4,6}", message = "PIN must be 4 to 6 digits") String pin,
            @Min(1) @Max(10) Integer ttl) {}

    /**
     * USER only. The user's own phone builds and encrypts a payment and keeps it.
     * The sender is always the logged-in user: the vpa claim of the JWT.
     */
    @PostMapping("/demo/send")
    public ResponseEntity<?> send(@Valid @RequestBody SendRequest req, @AuthenticationPrincipal Jwt jwt) {
        String me = jwt.getClaimAsString("vpa");
        if (me == null || (req.senderVpa() != null && !req.senderVpa().equals(me))) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of(
                    "error", "forbidden",
                    "message", "You can only send money from your own account (" + me + ")."));
        }
        PaymentInstruction instruction = new PaymentInstruction(me, req.receiverVpa(), req.amount(),
                PhoneCrypto.sha256Hex(req.pin()), UUID.randomUUID().toString(), Instant.now().toEpochMilli());
        MeshPacket packet = new MeshPacket(UUID.randomUUID().toString(), req.ttl() == null ? 5 : req.ttl(),
                Instant.now().toEpochMilli(), crypto.encrypt(instruction, bank.publicKey()));
        mesh.inject(packet);
        metrics.counter("upi.mesh.injected").increment();

        return ResponseEntity.ok(Map.of(
                "packetId", packet.packetId(),
                "ciphertextPreview", packet.ciphertext().substring(0, 64) + "...",
                "ttl", packet.ttl(),
                "injectedAt", MeshSimulator.SENDER_DEVICE));
    }

    @GetMapping("/mesh/state")
    public Map<String, Object> state() {
        List<Map<String, Object>> devices = new ArrayList<>();
        for (VirtualDevice d : mesh.devices()) {
            devices.add(Map.of(
                    "deviceId", d.deviceId(),
                    "hasInternet", d.hasInternet(),
                    "packetCount", d.packetCount(),
                    "packetIds", d.packets().stream().map(p -> p.packetId().substring(0, 8)).toList()));
        }
        return Map.of("devices", devices, "notYetAtBank", mesh.notYetAtBank());
    }

    @PostMapping("/mesh/gossip")
    public Map<String, Object> gossip() {
        int transfers = mesh.gossipOnce();
        return Map.of("transfers", transfers, "deviceCounts", mesh.counts());
    }

    /**
     * Every bridge uploads everything it holds to payment-service, in parallel
     * (which also exercises the bank's concurrent-duplicate handling). The
     * caller's token is forwarded: the bank decides what this user may do.
     */
    @PostMapping("/mesh/flush")
    public Map<String, Object> flush(@RequestHeader(HttpHeaders.AUTHORIZATION) String authorization,
                                     @RequestHeader(value = "X-Request-ID", required = false) String requestId)
            throws Exception {
        List<MeshSimulator.BridgeUpload> uploads = mesh.pendingUploads();
        List<Map<String, Object>> results = new ArrayList<>();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<UploadResult>> futures = uploads.stream()
                    .map(up -> pool.submit(() -> bank.upload(up.packet(), up.bridgeNodeId(),
                            5 - up.packet().ttl(), authorization, requestId)))
                    .toList();
            for (int i = 0; i < uploads.size(); i++) {
                MeshSimulator.BridgeUpload up = uploads.get(i);
                UploadResult r = futures.get(i).get();
                if (r.reachedBank()) {
                    mesh.markKnownToBank(up.packet());
                }
                metrics.counter("upi.mesh.uploads", "outcome", r.outcome()).increment();
                results.add(Map.of(
                        "bridgeNode", up.bridgeNodeId(),
                        "packetId", up.packet().packetId().substring(0, 8),
                        "outcome", r.outcome(),
                        "reason", r.reason() == null ? "" : r.reason(),
                        "transactionId", r.transactionId() == null ? -1 : r.transactionId()));
            }
        }
        return Map.of("uploadsAttempted", uploads.size(), "results", results);
    }

    /** ADMIN only: empty every phone and ask the bank to forget its duplicate cache. */
    @PostMapping("/mesh/reset")
    public Map<String, Object> reset(@RequestHeader(HttpHeaders.AUTHORIZATION) String authorization) {
        mesh.reset();
        bank.forgetKey();
        long cleared = bank.clearDuplicateCache(authorization);
        return Map.of("status", "mesh and idempotency cache cleared", "bankCacheEntriesCleared", cleared);
    }
}
