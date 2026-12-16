package com.demo.upimesh.mesh.bank;

import com.demo.upimesh.mesh.phone.MeshPacket;
import com.demo.upimesh.mesh.phone.PhoneCrypto;
import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.security.PublicKey;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Talks to payment-service ("the bank") over its public HTTP API, the same way
 * a real phone does. No shared database, no shared code: only the API contract.
 *
 * The caller's JWT is passed through unchanged, so the bank applies its own
 * authentication, per-user rate limits and audit to every upload.
 */
@Component
public class BankClient {

    private static final Logger log = LoggerFactory.getLogger(BankClient.class);

    private final RestClient http;
    private final AtomicReference<PublicKey> cachedKey = new AtomicReference<>();

    public BankClient(RestClient.Builder builder, @Value("${upi.bank.url}") String bankUrl) {
        // Timeouts: spring.http.client.connect-timeout / read-timeout (application.properties)
        this.http = builder.baseUrl(bankUrl).build();
    }

    /**
     * The bank's public key. Phones download it while online and keep it for
     * offline payments; here it is fetched once and cached.
     */
    public PublicKey publicKey() {
        PublicKey key = cachedKey.get();
        if (key == null) {
            JsonNode body = http.get().uri("/api/server-key").retrieve().body(JsonNode.class);
            if (body == null || !body.hasNonNull("publicKey")) {
                throw new BankUnavailableException("payment-service returned no public key");
            }
            key = PhoneCrypto.parsePublicKey(body.get("publicKey").asText());
            cachedKey.set(key);
            log.info("Fetched the bank's public key (fingerprint {})", body.path("fingerprint").asText("?"));
        }
        return key;
    }

    /** Forget the cached key (after a reset, in case the bank's key changed). */
    public void forgetKey() {
        cachedKey.set(null);
    }

    /** A bridge phone with internet uploads one packet. Never throws: failures become an ERROR outcome. */
    public UploadResult upload(MeshPacket packet, String bridgeNodeId, int hopCount,
                               String authorization, String requestId) {
        try {
            JsonNode body = http.post().uri("/api/bridge/ingest")
                    .header(HttpHeaders.AUTHORIZATION, authorization)
                    .header("X-Bridge-Node-Id", bridgeNodeId)
                    .header("X-Hop-Count", String.valueOf(hopCount))
                    .headers(h -> { if (requestId != null) h.set("X-Request-ID", requestId); })
                    .body(packet)
                    .retrieve()
                    .body(JsonNode.class);
            if (body == null) {
                return UploadResult.error("empty response from payment-service");
            }
            return new UploadResult(body.path("outcome").asText("ERROR"),
                    body.hasNonNull("reason") ? body.get("reason").asText() : null,
                    body.hasNonNull("transactionId") ? body.get("transactionId").asLong() : null);
        } catch (RestClientResponseException e) {
            String reason = switch (e.getStatusCode().value()) {
                case 401 -> "unauthorized";
                case 429 -> "rate_limited";
                default -> "bank_http_" + e.getStatusCode().value();
            };
            return UploadResult.error(reason);
        } catch (RestClientException e) {
            log.warn("Upload of packet {} failed: {}", packet.packetId(), e.getMessage());
            return UploadResult.error("bank_unreachable");
        }
    }

    /** Admin: ask the bank to forget its fast duplicate-check cache (used by reset). */
    public long clearDuplicateCache(String authorization) {
        JsonNode body = http.post().uri("/api/admin/idempotency/clear")
                .header(HttpHeaders.AUTHORIZATION, authorization)
                .retrieve().body(JsonNode.class);
        return body == null ? 0 : body.path("cleared").asLong();
    }

    /**
     * @param outcome what the bank said: ACCEPTED, SETTLED, REJECTED, DUPLICATE_DROPPED,
     *                INVALID or ERROR (temporary: safe to upload again later)
     */
    public record UploadResult(String outcome, String reason, Long transactionId) {
        static UploadResult error(String reason) {
            return new UploadResult("ERROR", reason, null);
        }

        /** The bank has this payment (whatever it decided), so it is no longer "in the mesh only". */
        public boolean reachedBank() {
            return !"ERROR".equals(outcome);
        }
    }

    public static class BankUnavailableException extends RuntimeException {
        public BankUnavailableException(String message) {
            super(message);
        }
    }
}
