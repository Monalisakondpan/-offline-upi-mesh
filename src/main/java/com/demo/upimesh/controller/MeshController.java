package com.demo.upimesh.controller;

import com.demo.upimesh.crypto.HybridCryptoService;
import com.demo.upimesh.model.MeshPacket;
import com.demo.upimesh.security.CurrentUser;
import com.demo.upimesh.service.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.util.*;

/** The software mesh simulator that the dashboard drives. */
@RestController
@RequestMapping("/api")
public class MeshController {

    /** Every demo payment starts on the sender's own (offline) phone. */
    static final String SENDER_DEVICE = "phone-sender";

    private final DemoService demo;
    private final MeshSimulatorService mesh;
    private final BridgeIngestionService bridge;
    private final IdempotencyService idempotency;
    private final LedgerService ledger;
    private final HybridCryptoService crypto;

    public MeshController(DemoService demo, MeshSimulatorService mesh, BridgeIngestionService bridge,
                          IdempotencyService idempotency, LedgerService ledger, HybridCryptoService crypto) {
        this.demo = demo;
        this.mesh = mesh;
        this.bridge = bridge;
        this.idempotency = idempotency;
        this.ledger = ledger;
        this.crypto = crypto;
    }

    public record SendRequest(
            String senderVpa,                                           // optional: must be your own
            @NotBlank @Size(max = 100) String receiverVpa,
            @NotNull @DecimalMin("0.01") @Digits(integer = 17, fraction = 2) BigDecimal amount,
            @NotBlank @Pattern(regexp = "\\d{4,6}", message = "PIN must be 4 to 6 digits") String pin,
            @Min(1) @Max(10) Integer ttl) {}

    /**
     * USER only (SecurityConfig). Simulates the user's own phone: builds and
     * encrypts a payment and drops it into the mesh. The sender is always the
     * logged-in user; asking to pay from anyone else's account is refused.
     */
    @PostMapping("/demo/send")
    public ResponseEntity<?> send(@Valid @RequestBody SendRequest req, @AuthenticationPrincipal Jwt jwt)
            throws Exception {
        CurrentUser me = CurrentUser.from(jwt);
        if (req.senderVpa() != null && !req.senderVpa().equals(me.vpa())) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of(
                    "error", "forbidden",
                    "message", "You can only send money from your own account (" + me.vpa() + ")."));
        }
        MeshPacket packet = demo.createPacket(me.vpa(), req.receiverVpa(), req.amount(), req.pin(),
                req.ttl() == null ? 5 : req.ttl());
        mesh.inject(SENDER_DEVICE, packet);

        return ResponseEntity.ok(Map.of(
                "packetId", packet.getPacketId(),
                "ciphertextPreview", packet.getCiphertext().substring(0, 64) + "...",
                "ttl", packet.getTtl(),
                "injectedAt", SENDER_DEVICE));
    }

    @GetMapping("/mesh/state")
    public Map<String, Object> state() {
        List<Map<String, Object>> devices = new ArrayList<>();
        for (VirtualDevice d : mesh.getDevices()) {
            devices.add(Map.of(
                    "deviceId", d.getDeviceId(),
                    "hasInternet", d.hasInternet(),
                    "packetCount", d.packetCount(),
                    "packetIds", d.getHeldPackets().stream()
                            .map(p -> p.getPacketId().substring(0, 8))
                            .toList()));
        }
        // Phones keep their copies after a bridge uploads, so "held by a phone"
        // does not mean "unknown to the bank". Count only packets the ledger lacks.
        long notYetAtBank = mesh.getDevices().stream()
                .flatMap(d -> d.getHeldPackets().stream())
                .map(MeshPacket::getCiphertext)
                .distinct()
                .filter(ct -> !ledger.isRecorded(crypto.hashCiphertext(ct)))
                .count();

        return Map.of(
                "devices", devices,
                "notYetAtBank", notYetAtBank,
                "idempotencyCacheSize", idempotency.size());
    }

    @PostMapping("/mesh/gossip")
    public Map<String, Object> gossip() {
        MeshSimulatorService.GossipResult r = mesh.gossipOnce();
        return Map.of("transfers", r.transfers(), "deviceCounts", r.deviceCounts());
    }

    /**
     * Every bridge with internet uploads everything it holds, in parallel, to
     * exercise the concurrent-duplicate path.
     */
    @PostMapping("/mesh/flush")
    public Map<String, Object> flush() {
        List<MeshSimulatorService.BridgeUpload> uploads = mesh.collectBridgeUploads();
        List<Map<String, Object>> results = Collections.synchronizedList(new ArrayList<>());
        uploads.parallelStream().forEach(up -> {
            BridgeIngestionService.IngestResult r =
                    bridge.ingest(up.packet(), up.bridgeNodeId(), 5 - up.packet().getTtl());
            results.add(Map.of(
                    "bridgeNode", up.bridgeNodeId(),
                    "packetId", up.packet().getPacketId().substring(0, 8),
                    "outcome", r.outcome().name(),
                    "reason", r.reason() == null ? "" : r.reason(),
                    "transactionId", r.transactionId() == null ? -1 : r.transactionId()));
        });
        return Map.of("uploadsAttempted", uploads.size(), "results", results);
    }

    /** ADMIN only. */
    @PostMapping("/mesh/reset")
    public Map<String, Object> reset() {
        mesh.resetMesh();
        idempotency.clear();
        return Map.of("status", "mesh and idempotency cache cleared");
    }
}
