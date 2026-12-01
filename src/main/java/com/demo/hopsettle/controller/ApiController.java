package com.demo.hopsettle.controller;

import com.demo.hopsettle.crypto.HybridCryptoService;
import com.demo.hopsettle.crypto.ServerKeyHolder;
import com.demo.hopsettle.metrics.IngestMetrics;
import com.demo.hopsettle.model.*;
import com.demo.hopsettle.service.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.info.BuildProperties;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.security.MessageDigest;
import java.util.*;

/**
 * HTTP layer. Validates input, delegates to the services, and shapes JSON for the dashboard.
 * No payment logic lives here.
 */
@RestController
@RequestMapping("/api")
public class ApiController {

    private static final int DEFAULT_TTL = 5;

    @Autowired private ServerKeyHolder serverKey;
    @Autowired private HybridCryptoService crypto;
    @Autowired private DemoService demo;
    @Autowired private MeshSimulatorService mesh;
    @Autowired private BridgeIngestionService bridge;
    @Autowired private AccountRepository accountRepo;
    @Autowired private TransactionRepository txRepo;
    @Autowired private IdempotencyService idempotency;
    @Autowired private IngestMetrics metrics;
    @Autowired private ObjectProvider<BuildProperties> buildProperties;

    // ------------------------------------------------------------------ key

    @GetMapping("/server-key")
    public Map<String, String> getServerPublicKey() {
        return Map.of(
                "publicKey", serverKey.getPublicKeyBase64(),
                "fingerprint", keyFingerprint(),
                "algorithm", "RSA-2048 / OAEP-SHA256",
                "hybridScheme", "RSA-OAEP encrypts an AES-256-GCM session key"
        );
    }

    // ----------------------------------------------------------------- info

    /** Name, version and server-key fingerprint, shown in the dashboard header. */
    @GetMapping("/info")
    public Map<String, Object> info() {
        BuildProperties build = buildProperties.getIfAvailable();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", "HopSettle");
        m.put("version", build != null ? build.getVersion() : "dev");
        m.put("keyFingerprint", keyFingerprint());
        m.put("defaultTtl", DEFAULT_TTL);
        return m;
    }

    // ---------------------------------------------------------------- stats

    /** Aggregates for the dashboard stats row: ledger totals plus upload outcomes. */
    @GetMapping("/stats")
    public Map<String, Object> stats() {
        int packetsInMesh = 0;
        Set<String> distinctPackets = new HashSet<>();
        for (VirtualDevice d : mesh.getDevices()) {
            packetsInMesh += d.packetCount();
            d.getHeldPackets().forEach(p -> distinctPackets.add(p.getPacketId()));
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("settledCount", txRepo.countByStatus(Transaction.Status.SETTLED));
        m.put("rejectedCount", txRepo.countByStatus(Transaction.Status.REJECTED));
        m.put("settledVolume", txRepo.sumAmountByStatus(Transaction.Status.SETTLED));
        m.put("packetCopiesInMesh", packetsInMesh);
        m.put("distinctPacketsInMesh", distinctPackets.size());
        m.put("idempotencyCacheSize", idempotency.size());
        m.put("uploadOutcomes", metrics.snapshot());
        return m;
    }

    // ---------------------------------------------------------------- demo

    @PostMapping("/demo/send")
    public ResponseEntity<?> demoSend(@Valid @RequestBody DemoSendRequest req) throws Exception {
        if (!accountRepo.existsById(req.senderVpa)) {
            throw new IllegalArgumentException("Unknown sender VPA: " + req.senderVpa);
        }
        if (!accountRepo.existsById(req.receiverVpa)) {
            throw new IllegalArgumentException("Unknown receiver VPA: " + req.receiverVpa);
        }
        String startDevice = req.startDevice == null ? "phone-alice" : req.startDevice;
        if (mesh.getDevice(startDevice) == null) {
            throw new IllegalArgumentException("Unknown device: " + startDevice);
        }

        MeshPacket packet = demo.createPacket(
                req.senderVpa, req.receiverVpa, req.amount, req.pin,
                req.ttl == null ? DEFAULT_TTL : req.ttl);
        mesh.inject(startDevice, packet);
        return ResponseEntity.ok(Map.of(
                "packetId", packet.getPacketId(),
                "ciphertextPreview", packet.getCiphertext().substring(0, 64) + "...",
                "ciphertextBytes", packet.getCiphertext().length() * 3 / 4,
                "ttl", packet.getTtl(),
                "injectedAt", startDevice
        ));
    }

    public static class DemoSendRequest {
        @NotBlank(message = "sender is required")
        public String senderVpa;

        @NotBlank(message = "receiver is required")
        public String receiverVpa;

        @NotNull(message = "amount is required")
        @DecimalMin(value = "0.01", message = "amount must be at least ₹0.01")
        @DecimalMax(value = "100000.00", message = "amount must be at most ₹1,00,000")
        @Digits(integer = 6, fraction = 2, message = "amount can have at most 2 decimal places")
        public BigDecimal amount;

        @NotNull(message = "PIN is required")
        @Pattern(regexp = "\\d{4,6}", message = "PIN must be 4 to 6 digits")
        public String pin;

        @Min(value = 1, message = "TTL must be at least 1")
        @Max(value = 10, message = "TTL must be at most 10")
        public Integer ttl;

        public String startDevice;

        @AssertTrue(message = "sender and receiver must be different")
        public boolean isDistinctParties() {
            return senderVpa == null || !senderVpa.equals(receiverVpa);
        }
    }

    /**
     * Attack demo: craft a payment the way an attacker could — fetch the server's
     * public key, encrypt a fresh, well-formed payment naming any sender — but
     * WITHOUT a valid signature, because the attacker doesn't hold that account's
     * device key. The server must reject it as {@code signature_invalid}, proving
     * that encryption alone is not proof of origin.
     */
    @PostMapping("/demo/impersonate")
    public ResponseEntity<?> demoImpersonate(@Valid @RequestBody DemoSendRequest req) throws Exception {
        if (!accountRepo.existsById(req.senderVpa) || !accountRepo.existsById(req.receiverVpa)) {
            throw new IllegalArgumentException("Unknown account");
        }
        PaymentInstruction forged = new PaymentInstruction(
                req.senderVpa, req.receiverVpa, req.amount, "x",
                UUID.randomUUID().toString(), System.currentTimeMillis());
        // Deliberately no valid signature (an attacker cannot produce one).
        String ciphertext = crypto.encrypt(forged, serverKey.getPublicKey());

        MeshPacket packet = new MeshPacket();
        packet.setPacketId(UUID.randomUUID().toString());
        packet.setTtl(1);
        packet.setCreatedAt(System.currentTimeMillis());
        packet.setCiphertext(ciphertext);

        BridgeIngestionService.IngestResult r = bridge.ingest(packet, "attacker", 1);
        metrics.record(r.outcome());
        return ResponseEntity.ok(r);
    }

    // -------------------------------------------------------------- mesh sim

    @GetMapping("/mesh/state")
    public Map<String, Object> meshState() {
        List<Map<String, Object>> deviceData = new ArrayList<>();
        for (VirtualDevice d : mesh.getDevices()) {
            List<MeshPacket> held = new ArrayList<>(d.getHeldPackets());
            deviceData.add(Map.of(
                    "deviceId", d.getDeviceId(),
                    "hasInternet", d.hasInternet(),
                    "packetCount", held.size(),
                    "packetIds", held.stream()
                            .map(p -> p.getPacketId().substring(0, 8))
                            .toList(),
                    "packets", held.stream()
                            .map(p -> Map.of(
                                    "id", p.getPacketId().substring(0, 8),
                                    "ttl", p.getTtl(),
                                    "createdAt", p.getCreatedAt()))
                            .toList()
            ));
        }
        return Map.of(
                "devices", deviceData,
                "idempotencyCacheSize", idempotency.size()
        );
    }

    @PostMapping("/mesh/gossip")
    public Map<String, Object> meshGossip() {
        MeshSimulatorService.GossipResult r = mesh.gossipOnce();
        return Map.of(
                "transfers", r.transfers(),
                "deviceCounts", r.deviceCounts()
        );
    }

    @PostMapping("/mesh/flush")
    public Map<String, Object> meshFlush() {
        List<MeshSimulatorService.BridgeUpload> uploads = mesh.collectBridgeUploads();
        List<Map<String, Object>> results = new ArrayList<>();

        // Upload them in parallel to actually exercise concurrent idempotency.
        uploads.parallelStream().forEach(up -> {
            BridgeIngestionService.IngestResult r =
                    bridge.ingest(up.packet(), up.bridgeNodeId(), DEFAULT_TTL - up.packet().getTtl());
            metrics.record(r.outcome());
            synchronized (results) {
                results.add(Map.of(
                        "bridgeNode", up.bridgeNodeId(),
                        "packetId", up.packet().getPacketId().substring(0, 8),
                        "outcome", r.outcome(),
                        "reason", r.reason() == null ? "" : r.reason(),
                        "transactionId", r.transactionId() == null ? -1 : r.transactionId()
                ));
            }
        });

        return Map.of(
                "uploadsAttempted", uploads.size(),
                "results", results
        );
    }

    @PostMapping("/mesh/reset")
    public Map<String, Object> meshReset() {
        mesh.resetMesh();
        idempotency.clear();
        return Map.of("status", "mesh and idempotency cache cleared");
    }

    // -------------------------------------------------------------- bridge

    @PostMapping("/bridge/ingest")
    public ResponseEntity<?> ingest(
            @Valid @RequestBody MeshPacket packet,
            @RequestHeader(value = "X-Bridge-Node-Id", defaultValue = "unknown") String bridgeNodeId,
            @RequestHeader(value = "X-Hop-Count", defaultValue = "0") int hopCount) {
        BridgeIngestionService.IngestResult r = bridge.ingest(packet, bridgeNodeId, hopCount);
        metrics.record(r.outcome());
        return ResponseEntity.ok(r);
    }

    // ------------------------------------------------------------- accounts

    @GetMapping("/accounts")
    public List<Account> listAccounts() {
        return accountRepo.findAll();
    }

    @GetMapping("/transactions")
    public List<Transaction> listTransactions() {
        return txRepo.findTop20ByOrderByIdDesc();
    }

    // -------------------------------------------------------------- helpers

    /** Short, human-comparable fingerprint: first 16 hex chars of SHA-256(public key). */
    private String keyFingerprint() {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(serverKey.getPublicKey().getEncoded());
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8; i++) sb.append(String.format("%02x", d[i]));
            return sb.toString().replaceAll("(.{4})(?!$)", "$1:");
        } catch (Exception e) {
            return "unavailable";
        }
    }
}
