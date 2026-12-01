package com.demo.hopsettle.crypto;

import org.springframework.stereotype.Component;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Holds one Ed25519 signing key pair per account (VPA).
 *
 * This simulates reality: in a real deployment the <b>private</b> key lives only
 * on the user's phone, and the user registers the matching <b>public</b> key with
 * the server once. Here, because the same JVM plays both the sender's phone and
 * the server, we keep both halves — but the two sides use them strictly in those
 * roles:
 *
 * <ul>
 *   <li>the simulated sender phone ({@code DemoService}) signs with the private key;</li>
 *   <li>the server ({@code BridgeIngestionService}) only ever verifies with the public key.</li>
 * </ul>
 *
 * Keys are created on first use for a given VPA and reused thereafter, so a
 * signature made for an account always verifies against the same public key.
 */
@Component
public class AccountKeyRegistry {

    private final Map<String, KeyPair> keys = new ConcurrentHashMap<>();

    private KeyPair keyPairFor(String vpa) {
        return keys.computeIfAbsent(vpa, v -> {
            try {
                KeyPairGenerator gen = KeyPairGenerator.getInstance("Ed25519");
                return gen.generateKeyPair();
            } catch (Exception e) {
                throw new IllegalStateException("Could not generate Ed25519 key for " + v, e);
            }
        });
    }

    /** The private signing key for a device/account — used only by the simulated phone. */
    public PrivateKey privateKey(String vpa) {
        return keyPairFor(vpa).getPrivate();
    }

    /** The public verification key the server holds for an account. */
    public PublicKey publicKey(String vpa) {
        return keyPairFor(vpa).getPublic();
    }

    /** Base64 of the account's public key (for display / a hypothetical registration API). */
    public String publicKeyBase64(String vpa) {
        return Base64.getEncoder().encodeToString(publicKey(vpa).getEncoded());
    }
}
