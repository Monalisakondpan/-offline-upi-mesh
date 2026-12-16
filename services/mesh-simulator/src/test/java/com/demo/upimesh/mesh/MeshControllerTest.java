package com.demo.upimesh.mesh;

import com.demo.upimesh.mesh.bank.BankClient;
import com.demo.upimesh.mesh.bank.BankClient.UploadResult;
import com.demo.upimesh.mesh.security.RevokedTokens;
import com.demo.upimesh.mesh.sim.MeshSimulator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.security.KeyPairGenerator;
import java.security.PublicKey;

import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** The dashboard's mesh API: who may do what, and the inject → gossip → upload flow. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class MeshControllerTest {

    @Autowired private MockMvc mvc;
    @Autowired private MeshSimulator mesh;
    @MockitoBean private BankClient bank;
    @MockitoBean private RevokedTokens revoked;

    private static final PublicKey BANK_KEY;
    static {
        try {
            KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
            g.initialize(2048);
            BANK_KEY = g.generateKeyPair().getPublic();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @BeforeEach
    void setUp() {
        mesh.reset();
        when(bank.publicKey()).thenReturn(BANK_KEY);
    }

    private static final String PAY_BOB = "{\"receiverVpa\":\"bob@demo\",\"amount\":10,\"pin\":\"1234\"}";

    @Test
    void sendNeedsALoggedInUser() throws Exception {
        mvc.perform(post("/api/demo/send").contentType(MediaType.APPLICATION_JSON).content(PAY_BOB))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/demo/send").header("Authorization", TestTokens.admin())
                        .contentType(MediaType.APPLICATION_JSON).content(PAY_BOB))
                .andExpect(status().isForbidden());
    }

    @Test
    void tokensFromAnotherIssuerOrRevokedAreRefused() throws Exception {
        mvc.perform(get("/api/mesh/state").header("Authorization",
                        TestTokens.token("alice", "USER", "alice@demo", "someone-else", "x")))
                .andExpect(status().isUnauthorized());
        when(revoked.isRevoked("logged-out")).thenReturn(true);
        mvc.perform(get("/api/mesh/state").header("Authorization",
                        TestTokens.token("alice", "USER", "alice@demo", "upi-offline-mesh", "logged-out")))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void userCannotSendFromSomeoneElsesAccount() throws Exception {
        mvc.perform(post("/api/demo/send").header("Authorization", TestTokens.user("alice"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"senderVpa\":\"bob@demo\",\"receiverVpa\":\"alice@demo\",\"amount\":100,\"pin\":\"1234\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message", containsString("own account")));
    }

    @Test
    void invalidSendIsA400WithAReason() throws Exception {
        mvc.perform(post("/api/demo/send").header("Authorization", TestTokens.user("alice"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"receiverVpa\":\"bob@demo\",\"amount\":0,\"pin\":\"12\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("validation_failed"))
                .andExpect(jsonPath("$.fields.amount").exists())
                .andExpect(jsonPath("$.fields.pin").exists());
    }

    @Test
    void injectGossipUploadForwardsTheUsersTokenToTheBank() throws Exception {
        String alice = TestTokens.user("alice");
        when(bank.upload(any(), eq("phone-bridge"), anyInt(), eq(alice), any()))
                .thenReturn(new UploadResult("ACCEPTED", null, 42L));

        mvc.perform(post("/api/demo/send").header("Authorization", alice)
                        .contentType(MediaType.APPLICATION_JSON).content(PAY_BOB))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.injectedAt").value("phone-sender"));
        mvc.perform(get("/api/mesh/state").header("Authorization", alice))
                .andExpect(jsonPath("$.notYetAtBank").value(1));

        mvc.perform(post("/api/mesh/flush").header("Authorization", alice))
                .andExpect(jsonPath("$.uploadsAttempted").value(0));   // nobody with internet has it yet
        mvc.perform(post("/api/mesh/gossip").header("Authorization", alice))
                .andExpect(jsonPath("$.transfers").value(4))
                .andExpect(jsonPath("$.deviceCounts.phone-bridge").value(1));
        mvc.perform(post("/api/mesh/flush").header("Authorization", alice).header("X-Request-ID", "r-1"))
                .andExpect(jsonPath("$.uploadsAttempted").value(1))
                .andExpect(jsonPath("$.results[0].outcome").value("ACCEPTED"))
                .andExpect(jsonPath("$.results[0].transactionId").value(42));

        verify(bank).upload(any(), eq("phone-bridge"), eq(1), eq(alice), eq("r-1"));
        mvc.perform(get("/api/mesh/state").header("Authorization", alice))
                .andExpect(jsonPath("$.notYetAtBank").value(0));
    }

    @Test
    void aFailedUploadLeavesThePaymentInTheMesh() throws Exception {
        String bob = TestTokens.user("bob");
        when(bank.upload(any(), any(), anyInt(), any(), any())).thenReturn(new UploadResult("ERROR", "bank_unreachable", null));
        mvc.perform(post("/api/demo/send").header("Authorization", bob)
                .contentType(MediaType.APPLICATION_JSON).content("{\"receiverVpa\":\"carol@demo\",\"amount\":1,\"pin\":\"1234\"}"));
        mvc.perform(post("/api/mesh/gossip").header("Authorization", bob));
        mvc.perform(post("/api/mesh/flush").header("Authorization", bob))
                .andExpect(jsonPath("$.results[0].reason").value("bank_unreachable"));
        mvc.perform(get("/api/mesh/state").header("Authorization", bob))
                .andExpect(jsonPath("$.notYetAtBank").value(1));
    }

    @Test
    void ttlStopsGossip() throws Exception {
        String carol = TestTokens.user("carol");
        mvc.perform(post("/api/demo/send").header("Authorization", carol).contentType(MediaType.APPLICATION_JSON)
                .content("{\"receiverVpa\":\"dave@demo\",\"amount\":1,\"pin\":\"1234\",\"ttl\":1}"));
        mvc.perform(post("/api/mesh/gossip").header("Authorization", carol)).andExpect(jsonPath("$.transfers").value(4));
        // Every copy now has TTL 0: nobody forwards it any further.
        mvc.perform(post("/api/mesh/gossip").header("Authorization", carol)).andExpect(jsonPath("$.transfers").value(0));
    }

    @Test
    void onlyAdminCanResetAndResetAlsoClearsTheBanksCache() throws Exception {
        mvc.perform(post("/api/mesh/reset").header("Authorization", TestTokens.user("bob")))
                .andExpect(status().isForbidden());
        String admin = TestTokens.admin();
        when(bank.clearDuplicateCache(admin)).thenReturn(3L);
        mvc.perform(post("/api/mesh/reset").header("Authorization", admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.bankCacheEntriesCleared").value(3));
        verify(bank).forgetKey();
    }

    @Test
    void bankDownIsA502NotA500() throws Exception {
        when(bank.publicKey()).thenThrow(new BankClient.BankUnavailableException("down"));
        mvc.perform(post("/api/demo/send").header("Authorization", TestTokens.user("dave"))
                        .contentType(MediaType.APPLICATION_JSON).content(PAY_BOB))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.error").value("bank_unavailable"));
    }
}
