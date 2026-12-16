package com.demo.upimesh.security;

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
    void userCannotSendFromSomeoneElsesAccount() throws Exception {
        mvc.perform(post("/api/demo/send").header("Authorization", bearer("alice", "demo1234"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"senderVpa\":\"bob@demo\",\"receiverVpa\":\"alice@demo\",\"amount\":100,\"pin\":\"1234\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message", containsString("own account")));
    }

    @Test
    void userCanSendFromOwnAccount() throws Exception {
        mvc.perform(post("/api/demo/send").header("Authorization", bearer("alice", "demo1234"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"receiverVpa\":\"bob@demo\",\"amount\":10,\"pin\":\"1234\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.injectedAt").value("phone-sender"));
    }

    @Test
    void adminHasNoAccountSoCannotSendMoney() throws Exception {
        mvc.perform(post("/api/demo/send").header("Authorization", bearer("admin", "admin1234"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"receiverVpa\":\"bob@demo\",\"amount\":10,\"pin\":\"1234\"}"))
                .andExpect(status().isForbidden());
    }

    @Test
    void onlyAdminCanResetTheMesh() throws Exception {
        mvc.perform(post("/api/mesh/reset").header("Authorization", bearer("bob", "demo1234")))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/mesh/reset").header("Authorization", bearer("admin", "admin1234")))
                .andExpect(status().isOk());
    }

    @Test
    void invalidSendRequestIsA400WithAReason() throws Exception {
        mvc.perform(post("/api/demo/send").header("Authorization", bearer("alice", "demo1234"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"receiverVpa\":\"bob@demo\",\"amount\":0,\"pin\":\"12\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("validation_failed"))
                .andExpect(jsonPath("$.fields.amount").exists())
                .andExpect(jsonPath("$.fields.pin").exists());
    }

    @Test
    void usersSeeOnlyTheirOwnTransactions() throws Exception {
        String alice = bearer("alice", "demo1234");
        String dave = bearer("dave", "demo1234");
        // Alice pays Bob through the mesh.
        mvc.perform(post("/api/demo/send").header("Authorization", alice).contentType(MediaType.APPLICATION_JSON)
                .content("{\"receiverVpa\":\"bob@demo\",\"amount\":5,\"pin\":\"1234\"}")).andExpect(status().isOk());
        mvc.perform(post("/api/mesh/gossip").header("Authorization", alice)).andExpect(status().isOk());
        String flush = mvc.perform(post("/api/mesh/flush").header("Authorization", alice))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        long txId = json.readTree(flush).get("results").get(0).get("transactionId").asLong();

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
