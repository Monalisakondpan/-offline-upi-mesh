package com.demo.upimesh.controller;

import com.demo.upimesh.crypto.ServerKeyHolder;
import com.demo.upimesh.model.MeshPacket;
import com.demo.upimesh.service.BridgeIngestionService;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/** What real phones talk to. */
@RestController
@RequestMapping("/api")
public class BridgeController {

    private final ServerKeyHolder serverKey;
    private final BridgeIngestionService bridge;

    public BridgeController(ServerKeyHolder serverKey, BridgeIngestionService bridge) {
        this.serverKey = serverKey;
        this.bridge = bridge;
    }

    /** Public: phones download this while online and cache it for offline payments. */
    @GetMapping("/server-key")
    public Map<String, String> serverPublicKey() {
        return Map.of(
                "publicKey", serverKey.getPublicKeyBase64(),
                "fingerprint", serverKey.fingerprint(),
                "algorithm", "RSA-2048 / OAEP-SHA256",
                "hybridScheme", "RSA-OAEP encrypts an AES-256-GCM session key");
    }

    /**
     * THE PRODUCTION ENDPOINT. A logged-in phone that has internet POSTs every
     * mesh packet it is carrying. Rate-limited per user (RateLimitFilter).
     */
    @PostMapping("/bridge/ingest")
    public ResponseEntity<BridgeIngestionService.IngestResult> ingest(
            @Valid @RequestBody MeshPacket packet,
            @RequestHeader(value = "X-Bridge-Node-Id", defaultValue = "unknown") String bridgeNodeId,
            @RequestHeader(value = "X-Hop-Count", defaultValue = "0") int hopCount) {
        BridgeIngestionService.IngestResult result = bridge.ingest(packet, bridgeNodeId, hopCount);
        // 202 Accepted: recorded and queued; the result is pushed to sender and receiver.
        return result.outcome() == BridgeIngestionService.Outcome.ACCEPTED
                ? ResponseEntity.accepted().body(result)
                : ResponseEntity.ok(result);
    }
}
