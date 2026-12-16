package com.demo.upimesh.mesh;

import com.demo.upimesh.mesh.bank.BankClient;
import com.demo.upimesh.mesh.bank.BankClient.UploadResult;
import com.demo.upimesh.mesh.phone.MeshPacket;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.security.KeyPairGenerator;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

/** The HTTP contract with payment-service, against a fake bank. */
class BankClientTest {

    private MockRestServiceServer server;
    private BankClient bank;
    private final MeshPacket packet = new MeshPacket("p-1", 4, 1L, "Y2lwaGVy");

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        bank = new BankClient(builder, "http://bank");
    }

    @Test
    void uploadForwardsTokenAndHeadersAndReadsTheOutcome() {
        server.expect(requestTo("http://bank/api/bridge/ingest"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("Authorization", "Bearer t"))
                .andExpect(header("X-Bridge-Node-Id", "phone-bridge"))
                .andExpect(header("X-Hop-Count", "1"))
                .andExpect(header("X-Request-ID", "r-9"))
                .andExpect(jsonPath("$.ciphertext").value("Y2lwaGVy"))
                .andRespond(withStatus(HttpStatus.ACCEPTED).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"outcome\":\"ACCEPTED\",\"packetHash\":\"h\",\"reason\":null,\"transactionId\":7}"));

        UploadResult r = bank.upload(packet, "phone-bridge", 1, "Bearer t", "r-9");

        assertEquals(new UploadResult("ACCEPTED", null, 7L), r);
        assertTrue(r.reachedBank());
        server.verify();
    }

    @Test
    void rateLimitAndAuthFailuresBecomeErrorOutcomes() {
        server.expect(requestTo("http://bank/api/bridge/ingest")).andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS));
        server.expect(requestTo("http://bank/api/bridge/ingest")).andRespond(withStatus(HttpStatus.UNAUTHORIZED));
        server.expect(requestTo("http://bank/api/bridge/ingest")).andRespond(withServerError());

        assertEquals("rate_limited", bank.upload(packet, "b", 0, "Bearer t", null).reason());
        assertEquals("unauthorized", bank.upload(packet, "b", 0, "Bearer t", null).reason());
        UploadResult down = bank.upload(packet, "b", 0, "Bearer t", null);
        assertEquals("ERROR", down.outcome());
        assertFalse(down.reachedBank(), "the payment is still only in the mesh");
    }

    @Test
    void publicKeyIsFetchedOnceAndCached() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(2048);
        String key = Base64.getEncoder().encodeToString(g.generateKeyPair().getPublic().getEncoded());
        server.expect(requestTo("http://bank/api/server-key"))
                .andRespond(withSuccess("{\"publicKey\":\"" + key + "\",\"fingerprint\":\"f\"}", MediaType.APPLICATION_JSON));

        assertSame(bank.publicKey(), bank.publicKey());
        server.verify();   // exactly one request
    }

    @Test
    void clearDuplicateCacheCallsTheAdminEndpoint() {
        server.expect(requestTo("http://bank/api/admin/idempotency/clear"))
                .andExpect(header("Authorization", "Bearer admin"))
                .andRespond(withSuccess("{\"cleared\":5}", MediaType.APPLICATION_JSON));
        assertEquals(5, bank.clearDuplicateCache("Bearer admin"));
    }
}
