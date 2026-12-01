package com.demo.hopsettle;

import com.demo.hopsettle.crypto.HybridCryptoService;
import com.demo.hopsettle.crypto.ServerKeyHolder;
import com.demo.hopsettle.model.AccountRepository;
import com.demo.hopsettle.model.PaymentInstruction;
import com.demo.hopsettle.service.IdempotencyService;
import com.demo.hopsettle.service.MeshSimulatorService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;

import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * End-to-end tests through the HTTP layer: input validation, the full
 * send → gossip → flush flow, and the rejection paths (stale, garbage, replay,
 * insufficient funds). Assertions on balances are relative because the Spring
 * context (and its H2 database) is shared across test classes.
 */
@SpringBootTest
@AutoConfigureMockMvc
class ApiControllerTest {

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper json;
    @Autowired private MeshSimulatorService mesh;
    @Autowired private IdempotencyService idempotency;
    @Autowired private AccountRepository accounts;
    @Autowired private HybridCryptoService crypto;
    @Autowired private ServerKeyHolder serverKey;

    @BeforeEach
    void resetMesh() {
        mesh.resetMesh();
        idempotency.clear();
    }

    private String sendBody(String from, String to, String amount, String pin) throws Exception {
        return json.writeValueAsString(Map.of(
                "senderVpa", from, "receiverVpa", to, "amount", new BigDecimal(amount), "pin", pin));
    }

    // ---------------------------------------------------------------- validation

    @Test
    void rejectsMissingAndInvalidFields() throws Exception {
        mvc.perform(post("/api/demo/send").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"senderVpa\":\"alice@demo\",\"receiverVpa\":\"bob@demo\",\"amount\":-5,\"pin\":\"12\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("validation_failed"))
                .andExpect(jsonPath("$.fields.amount").exists())
                .andExpect(jsonPath("$.fields.pin").exists());
    }

    @Test
    void rejectsSelfPayment() throws Exception {
        mvc.perform(post("/api/demo/send").contentType(MediaType.APPLICATION_JSON)
                        .content(sendBody("alice@demo", "alice@demo", "10", "1234")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("validation_failed"));
    }

    @Test
    void rejectsUnknownAccount() throws Exception {
        mvc.perform(post("/api/demo/send").contentType(MediaType.APPLICATION_JSON)
                        .content(sendBody("ghost@demo", "bob@demo", "10", "1234")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("bad_request"))
                .andExpect(jsonPath("$.message", containsString("ghost@demo")));
    }

    @Test
    void rejectsMalformedJson() throws Exception {
        mvc.perform(post("/api/demo/send").contentType(MediaType.APPLICATION_JSON).content("{not json"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("malformed_json"));
    }

    @Test
    void ingestRequiresCiphertext() throws Exception {
        mvc.perform(post("/api/bridge/ingest").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"packetId\":\"x\",\"ttl\":1,\"createdAt\":1}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fields.ciphertext").exists());
    }

    // ---------------------------------------------------------------- full flow

    @Test
    void sendGossipFlushSettlesOnceThenReplayIsDropped() throws Exception {
        BigDecimal carolBefore = accounts.findById("carol@demo").orElseThrow().getBalance();

        mvc.perform(post("/api/demo/send").contentType(MediaType.APPLICATION_JSON)
                        .content(sendBody("alice@demo", "carol@demo", "25.50", "1234")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.injectedAt").value("phone-alice"))
                .andExpect(jsonPath("$.ttl").value(5));

        mvc.perform(post("/api/mesh/gossip"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.transfers").value(4));

        mvc.perform(get("/api/mesh/state"))
                .andExpect(jsonPath("$.devices[*].packetCount", everyItem(is(1))))
                .andExpect(jsonPath("$.devices[0].packets[0].ttl").isNumber());

        mvc.perform(post("/api/mesh/flush"))
                .andExpect(jsonPath("$.uploadsAttempted").value(1))
                .andExpect(jsonPath("$.results[0].outcome").value("SETTLED"));

        // Same packet uploaded again — must be dropped, balance must not move twice.
        mvc.perform(post("/api/mesh/flush"))
                .andExpect(jsonPath("$.results[0].outcome").value("DUPLICATE_DROPPED"));

        BigDecimal carolAfter = accounts.findById("carol@demo").orElseThrow().getBalance();
        assertEquals(0, carolBefore.add(new BigDecimal("25.50")).compareTo(carolAfter));

        mvc.perform(get("/api/stats"))
                .andExpect(jsonPath("$.uploadOutcomes.SETTLED", greaterThanOrEqualTo(1)))
                .andExpect(jsonPath("$.uploadOutcomes.DUPLICATE_DROPPED", greaterThanOrEqualTo(1)))
                .andExpect(jsonPath("$.distinctPacketsInMesh").value(1));
    }

    // ---------------------------------------------------------------- rejection paths

    @Test
    void garbageCiphertextIsInvalid() throws Exception {
        byte[] junk = new byte[400];
        new java.util.Random(7).nextBytes(junk);
        String body = json.writeValueAsString(Map.of(
                "packetId", UUID.randomUUID().toString(), "ttl", 2, "createdAt", System.currentTimeMillis(),
                "ciphertext", Base64.getEncoder().encodeToString(junk)));

        mvc.perform(post("/api/bridge/ingest").contentType(MediaType.APPLICATION_JSON)
                        .header("X-Bridge-Node-Id", "attacker").content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.outcome").value("INVALID"))
                .andExpect(jsonPath("$.reason").value("decryption_failed"));
    }

    @Test
    void stalePacketIsRejectedAsReplay() throws Exception {
        long twoDaysAgo = System.currentTimeMillis() - Duration.ofDays(2).toMillis();
        PaymentInstruction old = new PaymentInstruction("alice@demo", "bob@demo",
                new BigDecimal("10.00"), "hash", UUID.randomUUID().toString(), twoDaysAgo);
        String body = json.writeValueAsString(Map.of(
                "packetId", UUID.randomUUID().toString(), "ttl", 1, "createdAt", twoDaysAgo,
                "ciphertext", crypto.encrypt(old, serverKey.getPublicKey())));

        mvc.perform(post("/api/bridge/ingest").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(jsonPath("$.outcome").value("INVALID"))
                .andExpect(jsonPath("$.reason").value("stale_packet"));
    }

    @Test
    void insufficientFundsIsRecordedAsRejectedAndMovesNoMoney() throws Exception {
        BigDecimal daveBefore = accounts.findById("dave@demo").orElseThrow().getBalance();
        BigDecimal bobBefore = accounts.findById("bob@demo").orElseThrow().getBalance();

        mvc.perform(post("/api/demo/send").contentType(MediaType.APPLICATION_JSON)
                        .content(sendBody("dave@demo", "bob@demo", "99999", "1234")))
                .andExpect(status().isOk());
        mvc.perform(post("/api/mesh/gossip"));
        mvc.perform(post("/api/mesh/flush"));

        assertEquals(0, daveBefore.compareTo(accounts.findById("dave@demo").orElseThrow().getBalance()));
        assertEquals(0, bobBefore.compareTo(accounts.findById("bob@demo").orElseThrow().getBalance()));
        mvc.perform(get("/api/transactions"))
                .andExpect(jsonPath("$[0].senderVpa").value("dave@demo"))
                .andExpect(jsonPath("$[0].status").value("REJECTED"));
    }

    // ---------------------------------------------------------------- info / health

    @Test
    void infoAndHealthEndpointsRespond() throws Exception {
        mvc.perform(get("/api/info"))
                .andExpect(jsonPath("$.name").value("HopSettle"))
                .andExpect(jsonPath("$.keyFingerprint", matchesPattern("([0-9a-f]{4}:){3}[0-9a-f]{4}")));
        mvc.perform(get("/actuator/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));
    }

    @Test
    void dashboardIsServed() throws Exception {
        mvc.perform(get("/"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("HopSettle")));
    }
}
