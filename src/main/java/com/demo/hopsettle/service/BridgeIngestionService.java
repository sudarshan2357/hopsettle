package com.demo.hopsettle.service;

import com.demo.hopsettle.crypto.HybridCryptoService;
import com.demo.hopsettle.crypto.PaymentSigner;
import com.demo.hopsettle.model.MeshPacket;
import com.demo.hopsettle.model.PaymentInstruction;
import com.demo.hopsettle.model.Transaction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import java.time.Instant;

/**
 * Orchestrates the full server-side pipeline for one inbound packet from a
 * bridge node:
 *
 *   1. Hash the ciphertext (of the DECODED bytes).
 *   2. Try to claim that hash via the idempotency cache.
 *      - If already claimed: this is a duplicate. Drop it.
 *   3. Decrypt the ciphertext with the server's private key.
 *      - If decryption fails: tampered or junk. Reject.
 *   4. Check freshness — reject if signedAt is too old (replay protection).
 *   5. Verify the sender's Ed25519 signature — reject if it doesn't match the
 *      public key registered for the claimed sender. This proves WHO sent it;
 *      encryption alone only proves the payload is confidential and intact.
 *   6. Hand off to SettlementService for the actual debit/credit.
 *
 * Claim lifecycle: the claim is taken at step 2, before any work. Deterministic
 * rejections (bad decrypt, stale, bad signature, a genuine duplicate caught by
 * the DB unique constraint) keep the claim — re-delivering the same bytes would
 * fail identically. Only a transient settlement failure releases the claim, so
 * the payment can still succeed on a later delivery.
 */
@Service
public class BridgeIngestionService {

    private static final Logger log = LoggerFactory.getLogger(BridgeIngestionService.class);

    @Autowired private HybridCryptoService crypto;
    @Autowired private IdempotencyService idempotency;
    @Autowired private SettlementService settlement;
    @Autowired private PaymentSigner signer;

    @Value("${hopsettle.packet-max-age-seconds:86400}")
    private long maxAgeSeconds;

    public IngestResult ingest(MeshPacket packet, String bridgeNodeId, int hopCount) {
        String packetHash;
        try {
            packetHash = crypto.hashCiphertext(packet.getCiphertext());
        } catch (Exception e) {
            log.warn("Could not hash packet ciphertext: {}", e.getMessage());
            return IngestResult.invalid("?", "unreadable_ciphertext");
        }
        String shortHash = packetHash.substring(0, 12) + "...";

        // ---- Idempotency gate ----
        if (!idempotency.claim(packetHash)) {
            log.info("DUPLICATE packet {} from bridge {} — dropped", shortHash, bridgeNodeId);
            return IngestResult.duplicate(packetHash);
        }

        // ---- Decrypt (deterministic: keep the claim on failure) ----
        PaymentInstruction instruction;
        try {
            instruction = crypto.decrypt(packet.getCiphertext());
        } catch (Exception e) {
            log.warn("Decryption failed for packet {}: {}", shortHash, e.getMessage());
            return IngestResult.invalid(packetHash, "decryption_failed");
        }

        // ---- Freshness check (replay protection) ----
        if (instruction.getSignedAt() == null || instruction.getAmount() == null) {
            return IngestResult.invalid(packetHash, "malformed_payload");
        }
        long ageSeconds = (Instant.now().toEpochMilli() - instruction.getSignedAt()) / 1000;
        if (ageSeconds > maxAgeSeconds) {
            log.warn("Packet {} too old ({}s), rejected", shortHash, ageSeconds);
            return IngestResult.invalid(packetHash, "stale_packet");
        }
        if (ageSeconds < -300) { // small clock-skew tolerance
            return IngestResult.invalid(packetHash, "future_dated");
        }

        // ---- Authenticity: verify the sender's signature ----
        if (!signer.verify(instruction)) {
            log.warn("Signature check FAILED for packet {} claiming sender {}",
                    shortHash, instruction.getSenderVpa());
            return IngestResult.invalid(packetHash, "signature_invalid");
        }

        // ---- Settle ----
        try {
            Transaction tx = settlement.settle(instruction, packetHash, bridgeNodeId, hopCount);
            if (tx.getStatus() == Transaction.Status.REJECTED) {
                return IngestResult.rejected(packetHash, tx, "insufficient_funds");
            }
            return IngestResult.settled(packetHash, tx);
        } catch (DataIntegrityViolationException e) {
            // Defense in depth: the unique constraint on packet_hash / nonce fired,
            // so this exact signed payment has already settled. A true duplicate —
            // keep the claim.
            log.info("Packet {} hit a unique constraint — already settled, dropped", shortHash);
            return IngestResult.duplicate(packetHash);
        } catch (Exception e) {
            // Transient failure (DB error, optimistic-lock conflict). Not a duplicate:
            // release the claim so a later delivery of this packet can still settle.
            idempotency.release(packetHash);
            log.error("Transient settlement failure for packet {}: {} — claim released",
                    shortHash, e.getMessage());
            return IngestResult.invalid(packetHash, "settlement_retryable");
        }
    }

    public record IngestResult(String outcome, String packetHash, String reason, Long transactionId) {
        public static IngestResult settled(String hash, Transaction tx) {
            return new IngestResult("SETTLED", hash, null, tx.getId());
        }
        public static IngestResult rejected(String hash, Transaction tx, String reason) {
            return new IngestResult("REJECTED", hash, reason, tx.getId());
        }
        public static IngestResult duplicate(String hash) {
            return new IngestResult("DUPLICATE_DROPPED", hash, null, null);
        }
        public static IngestResult invalid(String hash, String reason) {
            return new IngestResult("INVALID", hash, reason, null);
        }
    }
}
