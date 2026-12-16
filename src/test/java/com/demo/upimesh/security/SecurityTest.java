package com.demo.upimesh.security;

import com.demo.upimesh.model.MeshPacket;
import com.demo.upimesh.service.DemoService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.math.BigDecimal;
import java.util.Base64;

import static org.hamcrest.Matchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Authentication (who are you?) and authorization (what may you do?) over real HTTP requests. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SecurityTest {

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper json;
    @Autowired private DemoService demo;

    // ---------------------------------------------------------- authentication

    @Test
    void loginReturnsSignedTokenWithRoleAndVpa() throws Exception {
        String token = login("alice", "demo1234");
        JsonNode claims = json.readTree(Base64.getUrlDecoder().decode(token.split("\\.")[1]));
        org.junit.jupiter.api.Assertions.assertEquals("alice", claims.get("sub").asText());
        org.junit.jupiter.api.Assertions.assertEquals("USER", claims.get("role").asText());
        org.junit.jupiter.api.Assertions.assertEquals("alice@demo", claims.get("vpa").asText());
    }

    @Test
    void wrongPasswordAndUnknownUserGetTheSameAnswer() throws Exception {
        postLogin("alice", "wrong-password").andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error").value("invalid_credentials"));
        postLogin("mallory", "demo1234").andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error").value("invalid_credentials"));
    }

    @Test
    void apiRequiresAToken() throws Exception {
        mvc.perform(get("/api/me")).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error").value("unauthorized"));
    }

    @Test
    void publicEndpointsNeedNoToken() throws Exception {
        mvc.perform(get("/")).andExpect(status().isOk());
        mvc.perform(get("/api/server-key")).andExpect(status().isOk())
                .andExpect(jsonPath("$.publicKey").isNotEmpty());
    }

    @Test
    void tamperedTokenIsRejected() throws Exception {
        String[] parts = login("bob", "demo1234").split("\\.");
        // Swap in a payload claiming ADMIN; the signature no longer matches.
        String forgedPayload = Base64.getUrlEncoder().withoutPadding().encodeToString(
                "{\"sub\":\"bob\",\"role\":\"ADMIN\",\"iss\":\"upi-offline-mesh\",\"exp\":9999999999}".getBytes());
        String forged = parts[0] + "." + forgedPayload + "." + parts[2];
        mvc.perform(get("/api/accounts").header("Authorization", "Bearer " + forged))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void logoutRevokesTheTokenImmediately() throws Exception {
        String token = login("carol", "demo1234");
        mvc.perform(get("/api/me").header("Authorization", "Bearer " + token)).andExpect(status().isOk());
        mvc.perform(post("/api/auth/logout").header("Authorization", "Bearer " + token)).andExpect(status().isOk());
        mvc.perform(get("/api/me").header("Authorization", "Bearer " + token)).andExpect(status().isUnauthorized());
    }

    // ----------------------------------------------------------- authorization

    @Test
    void meShowsOnlyMyOwnAccount() throws Exception {
        mvc.perform(get("/api/me").header("Authorization", bearer("alice", "demo1234")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.vpa").value("alice@demo"))
                .andExpect(jsonPath("$.account.balance").isNumber())
                .andExpect(jsonPath("$.account.pinHash").doesNotExist());
    }

    @Test
    void onlyAdminSeesAllAccounts() throws Exception {
        mvc.perform(get("/api/accounts").header("Authorization", bearer("alice", "demo1234")))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.error").value("forbidden"));
        mvc.perform(get("/api/accounts").header("Authorization", bearer("admin", "admin1234")))
                .andExpect(status().isOk()).andExpect(jsonPath("$", hasSize(4)));
    }

    @Test
    void onlyAdminCanClearTheDuplicateCacheOrSeeStats() throws Exception {
        mvc.perform(post("/api/admin/idempotency/clear").header("Authorization", bearer("bob", "demo1234")))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/admin/idempotency/clear").header("Authorization", bearer("admin", "admin1234")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.cleared").isNumber());
        mvc.perform(get("/api/admin/stats").header("Authorization", bearer("carol", "demo1234")))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/admin/stats").header("Authorization", bearer("admin", "admin1234")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.byStatus.SETTLED").isNumber())
                .andExpect(jsonPath("$.inFlight").isNumber());
    }

    @Test
    void everyResponseSaysWhichReplicaServedItAndEchoesTheRequestId() throws Exception {
        mvc.perform(get("/api/server-key").header("X-Request-ID", "req-123"))
                .andExpect(header().exists("X-Served-By"))
                .andExpect(header().string("X-Request-ID", "req-123"));
        // A request id that could inject into logs or headers is not echoed.
        mvc.perform(get("/api/server-key").header("X-Request-ID", "bad id\r\nX: y"))
                .andExpect(header().doesNotExist("X-Request-ID"));
    }

    @Test
    void meshAndWebSocketPathsAreNotServedHere() throws Exception {
        // They belong to mesh-simulator and notification-service (the gateway routes them).
        mvc.perform(post("/api/demo/send").header("Authorization", bearer("alice", "demo1234")))
                .andExpect(status().isNotFound());
        mvc.perform(get("/ws")).andExpect(status().isUnauthorized());
    }

    @Test
    void usersSeeOnlyTheirOwnTransactions() throws Exception {
        String alice = bearer("alice", "demo1234");
        String dave = bearer("dave", "demo1234");
        // Alice's phone encrypts a payment to Bob; a bridge uploads it.
        MeshPacket packet = demo.createPacket("alice@demo", "bob@demo", new BigDecimal("5"), "1234", 5);
        String upload = mvc.perform(post("/api/bridge/ingest").header("Authorization", alice)
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(packet)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        long txId = json.readTree(upload).get("transactionId").asLong();

        mvc.perform(get("/api/transactions/" + txId).header("Authorization", alice)).andExpect(status().isOk());
        mvc.perform(get("/api/transactions/" + txId).header("Authorization", bearer("bob", "demo1234")))
                .andExpect(status().isOk());
        // Dave was not involved: 404, so he cannot even tell the transaction exists.
        mvc.perform(get("/api/transactions/" + txId).header("Authorization", dave)).andExpect(status().isNotFound());
        mvc.perform(get("/api/transactions").header("Authorization", dave))
                .andExpect(jsonPath("$[*].id", not(hasItem((int) txId))));
        mvc.perform(get("/api/transactions/" + txId).header("Authorization", bearer("admin", "admin1234")))
                .andExpect(status().isOk());
    }

    // ---------------------------------------------------------------- helpers

    private ResultActions postLogin(String username, String password) throws Exception {
        return mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}"));
    }

    private String login(String username, String password) throws Exception {
        String body = postLogin(username, password).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return json.readTree(body).get("accessToken").asText();
    }

    private String bearer(String username, String password) throws Exception {
        return "Bearer " + login(username, password);
    }
}
