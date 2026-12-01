package com.demo.hopsettle.crypto;

import com.demo.hopsettle.model.PaymentInstruction;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.Signature;
import java.util.Base64;

/**
 * Signs and verifies a {@link PaymentInstruction} with the sender account's
 * Ed25519 key.
 *
 * <p>Why this exists: encryption proves only that the payload is confidential and
 * intact, not <em>who</em> created it. Anyone can fetch the server's public key
 * and encrypt a payment naming any account. The signature closes that hole: the
 * server verifies it against the public key it already holds for the claimed
 * sender, so a payment only settles if it was signed by that account's private
 * key (which never leaves the sender's device).</p>
 *
 * <p>The signature covers the fields that define the transfer. It deliberately
 * does <b>not</b> cover the signature field itself or the outer, unauthenticated
 * {@code MeshPacket} routing fields.</p>
 */
@Service
public class PaymentSigner {

    @Autowired private AccountKeyRegistry registry;

    /**
     * Canonical bytes to sign/verify: a fixed-order join of the transfer fields.
     * Both signer and verifier must build this identically.
     */
    static byte[] canonicalMessage(PaymentInstruction p) {
        String msg = String.join("|",
                n(p.getSenderVpa()),
                n(p.getReceiverVpa()),
                p.getAmount() == null ? "" : p.getAmount().toPlainString(),
                n(p.getNonce()),
                p.getSignedAt() == null ? "" : Long.toString(p.getSignedAt()));
        return msg.getBytes(StandardCharsets.UTF_8);
    }

    private static String n(String s) {
        return s == null ? "" : s;
    }

    /** Sign the instruction as the given sender account (simulated phone side). */
    public String sign(String senderVpa, PaymentInstruction instruction) {
        try {
            Signature sig = Signature.getInstance("Ed25519");
            sig.initSign(registry.privateKey(senderVpa));
            sig.update(canonicalMessage(instruction));
            return Base64.getEncoder().encodeToString(sig.sign());
        } catch (Exception e) {
            throw new IllegalStateException("Signing failed", e);
        }
    }

    /**
     * Verify the instruction's signature against the registered public key of its
     * claimed sender. Returns false for a missing, malformed or wrong signature.
     */
    public boolean verify(PaymentInstruction instruction) {
        String signature = instruction.getSignature();
        if (signature == null || signature.isBlank()) {
            return false;
        }
        try {
            Signature sig = Signature.getInstance("Ed25519");
            sig.initVerify(registry.publicKey(instruction.getSenderVpa()));
            sig.update(canonicalMessage(instruction));
            return sig.verify(Base64.getDecoder().decode(signature));
        } catch (Exception e) {
            return false;
        }
    }
}
