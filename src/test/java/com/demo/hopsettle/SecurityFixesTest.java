package com.demo.hopsettle;

import com.demo.hopsettle.crypto.HybridCryptoService;
import com.demo.hopsettle.crypto.ServerKeyHolder;
import com.demo.hopsettle.model.AccountRepository;
import com.demo.hopsettle.model.MeshPacket;
import com.demo.hopsettle.model.PaymentInstruction;
import com.demo.hopsettle.service.BridgeIngestionService;
import com.demo.hopsettle.service.BridgeIngestionService.IngestResult;
import com.demo.hopsettle.service.DemoService;
import com.demo.hopsettle.service.IdempotencyService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.math.BigDecimal;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression tests for the security fixes:
 *   #2 base64 re-encoding can no longer settle a payment twice,
 *   #4 insufficient funds returns a REJECTED outcome (not SETTLED),
 *   #1 a payment without a valid sender signature is rejected,
 *   #3 a released idempotency claim can be re-claimed.
 */
@SpringBootTest
class SecurityFixesTest {

    @Autowired private DemoService demo;
    @Autowired private BridgeIngestionService bridge;
    @Autowired private IdempotencyService idempotency;
    @Autowired private AccountRepository accounts;
    @Autowired private HybridCryptoService crypto;
    @Autowired private ServerKeyHolder serverKey;

    @BeforeEach
    void clear() {
        idempotency.clear();
    }

    private static MeshPacket packetOf(String ciphertext) {
        MeshPacket p = new MeshPacket();
        p.setPacketId(UUID.randomUUID().toString());
        p.setTtl(1);
        p.setCreatedAt(System.currentTimeMillis());
        p.setCiphertext(ciphertext);
        return p;
    }

    /** #2: the headline fix. Stripping the base64 '=' padding must NOT settle twice. */
    @Test
    void rePaddedPacketSettlesOnlyOnce() throws Exception {
        // Build a valid signed packet whose base64 actually carries '=' padding to strip.
        MeshPacket packet;
        do {
            packet = demo.createPacket("alice@demo", "bob@demo", new BigDecimal("10.00"), "1234", 5);
        } while (!packet.getCiphertext().endsWith("="));

        BigDecimal aliceBefore = accounts.findById("alice@demo").orElseThrow().getBalance();
        BigDecimal bobBefore = accounts.findById("bob@demo").orElseThrow().getBalance();

        IngestResult first = bridge.ingest(packet, "bridge-honest", 1);
        assertEquals("SETTLED", first.outcome());

        // A malicious relay strips the padding: different base64 text, identical bytes.
        String stripped = packet.getCiphertext().replaceAll("=+$", "");
        assertNotEquals(packet.getCiphertext(), stripped, "test needs a packet with padding");
        IngestResult replay = bridge.ingest(packetOf(stripped), "relay-malicious", 1);

        assertEquals("DUPLICATE_DROPPED", replay.outcome(),
                "re-padded packet must be caught as a duplicate, not settled again");

        // Money moved exactly once.
        assertEquals(0, aliceBefore.subtract(new BigDecimal("10.00"))
                .compareTo(accounts.findById("alice@demo").orElseThrow().getBalance()));
        assertEquals(0, bobBefore.add(new BigDecimal("10.00"))
                .compareTo(accounts.findById("bob@demo").orElseThrow().getBalance()));
    }

    /** #4: insufficient funds returns REJECTED, not SETTLED, and moves no money. */
    @Test
    void insufficientFundsReturnsRejectedOutcome() throws Exception {
        BigDecimal daveBefore = accounts.findById("dave@demo").orElseThrow().getBalance();
        MeshPacket packet = demo.createPacket("dave@demo", "bob@demo", new BigDecimal("99999.00"), "1234", 5);

        IngestResult r = bridge.ingest(packet, "bridge", 1);

        assertEquals("REJECTED", r.outcome());
        assertEquals("insufficient_funds", r.reason());
        assertNotNull(r.transactionId());
        assertEquals(0, daveBefore.compareTo(accounts.findById("dave@demo").orElseThrow().getBalance()));
    }

    /** #1: a well-formed, fresh, correctly-encrypted payment with no signature is rejected. */
    @Test
    void unsignedPaymentIsRejected() throws Exception {
        PaymentInstruction forged = new PaymentInstruction(
                "carol@demo", "dave@demo", new BigDecimal("50.00"), "x",
                UUID.randomUUID().toString(), System.currentTimeMillis());
        // No signature set — an attacker with only the public key cannot produce one.
        String ciphertext = crypto.encrypt(forged, serverKey.getPublicKey());

        IngestResult r = bridge.ingest(packetOf(ciphertext), "attacker", 1);

        assertEquals("INVALID", r.outcome());
        assertEquals("signature_invalid", r.reason());
    }

    /** #1: tampering with a signed field after signing invalidates the signature. */
    @Test
    void tamperedAmountFailsSignature() throws Exception {
        MeshPacket legit = demo.createPacket("alice@demo", "bob@demo", new BigDecimal("10.00"), "1234", 5);
        PaymentInstruction instr = crypto.decrypt(legit.getCiphertext());
        instr.setAmount(new BigDecimal("1000.00")); // signature was over ₹10, not ₹1000
        String tampered = crypto.encrypt(instr, serverKey.getPublicKey());

        IngestResult r = bridge.ingest(packetOf(tampered), "attacker", 1);

        assertEquals("INVALID", r.outcome());
        assertEquals("signature_invalid", r.reason());
    }

    /** #3: releasing a claim lets the same hash be claimed again (retry after transient failure). */
    @Test
    void releasedClaimCanBeReclaimed() {
        String hash = "deadbeef".repeat(8); // 64 hex chars
        assertTrue(idempotency.claim(hash), "first claim succeeds");
        assertFalse(idempotency.claim(hash), "second claim is a duplicate");
        idempotency.release(hash);
        assertTrue(idempotency.claim(hash), "after release, claim succeeds again");
    }
}
