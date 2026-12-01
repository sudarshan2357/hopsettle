# HopSettle

**HopSettle** is a learning project that explores how a UPI-style payment could be made with **no internet at the sender's end** and still settle safely later.

The scenario: you're in a basement with zero connectivity and want to send a friend ₹500. Your phone encrypts the payment and hands it to nearby phones over Bluetooth. The packet hops from phone to phone until *some* phone walks outside, gets 4G and quietly uploads it to the backend. The backend decrypts it, makes sure it is processed only once, and moves the money.

This repository contains:

- the **Spring Boot backend** that receives, verifies and settles payments, and
- a **software simulator of the phone mesh** plus a **live dashboard**, so the whole flow can be demonstrated on one laptop without Bluetooth hardware.

The concept is best described as **mesh-routed deferred settlement**: payment *instructions* travel offline, and *settlement* happens once any carrier reaches the internet.

---

## Table of contents

1. [What the project demonstrates](#what-the-project-demonstrates)
2. [Design decisions at a glance](#design-decisions-at-a-glance)
3. [How to run it](#how-to-run-it)
4. [The dashboard](#the-dashboard)
5. [The demo flow, step by step](#the-demo-flow-step-by-step)
6. [Architecture](#architecture)
7. [The three hard problems and how they're solved](#the-three-hard-problems-and-how-theyre-solved)
8. [File-by-file walkthrough](#file-by-file-walkthrough)
9. [API reference](#api-reference)
10. [Tests](#tests)
11. [Recent changes](#recent-changes)
12. [Simulated vs. production](#simulated-vs-production)
13. [Limitations of the concept](#limitations-of-the-concept)
14. [Roadmap](#roadmap)
15. [Troubleshooting](#troubleshooting)

---

## What the project demonstrates

Three properties, each visible in the dashboard and covered by tests:

1. **Confidentiality and integrity through untrusted carriers.** A payment passes through strangers' phones, and none of them can read it or change it without the server detecting it. *(Hybrid RSA-OAEP + AES-256-GCM encryption.)*
2. **Exactly-once settlement for honestly-forwarded packets.** If the same packet reaches the backend many times, even at the same instant through different bridge phones, money moves only once. *(Atomic claim on a hash of the packet.)*
3. **Tampered, stale and replayed packets are rejected** before they touch the ledger. *(GCM authentication tag, a 24-hour freshness window, and the same idempotency claim.)*

> **Known limits, stated up front.** These guarantees hold against honest carriers. A *malicious* carrier can still (a) re-encode a packet's base64 to dodge the duplicate check and settle it twice, and (b) craft a payment from any account, because the sender is not yet authenticated. Both are real gaps in the current code, explained in the [Roadmap](#roadmap) with their fixes. They are called out here rather than hidden.

---

## Design decisions at a glance

A short reference to the main choices and the reason for each:

| Question | Answer |
|---|---|
| How do strangers carry a payment without reading it? | It is encrypted with the **server's public key**. Only the server has the private key. |
| Why hybrid encryption instead of plain RSA? | RSA-2048 can encrypt at most ~190 bytes with OAEP-SHA256; the JSON payload is larger. So a random AES key encrypts the payload and RSA encrypts only that key. |
| Why AES-**GCM**? | It is *authenticated* encryption. Changing even one bit makes decryption fail, so tampering is detected, not just hidden. |
| How are duplicates stopped? | The server computes `SHA-256` of the ciphertext and atomically "claims" it (`ConcurrentHashMap.putIfAbsent`, the in-memory equivalent of Redis `SET NX`). Only the first claimer continues. This catches honest duplicates; see the caveat below. |
| Why dedupe *before* decrypting? | RSA decryption is the expensive step. Duplicates are dropped before any crypto work is done. |
| Why hash the ciphertext and not `packetId`? | `packetId` sits outside the encryption, so any relay can change it. Hashing the ciphertext is stronger, but not airtight: the hash is taken over the base64 *text*, and a malicious relay can re-pad it to the same bytes under a different hash (Roadmap #2). The robust key is the payload `nonce`. |
| What stops a replay weeks later? | `signedAt` is *inside* the encrypted payload; packets older than 24 hours are rejected. Within 24 hours the idempotency claim catches the repeat. |
| What if the cache fails? | The `transactions.packet_hash` column has a unique index, so the database refuses a second settlement of the same packet. |
| What about two payments racing on one account? | `@Transactional` settlement plus `@Version` optimistic locking on `Account` prevents lost updates. |

---

## How to run it

### Prerequisites

- **JDK 17 or newer** on `PATH` (or `JAVA_HOME` set). Check with `java -version`.
- Nothing else. No database, no Redis, no Maven install; the Maven wrapper downloads what it needs.

### Windows

From the project folder:

```powershell
.\mvnw.cmd spring-boot:run
```

In `cmd.exe` the `.\` prefix is optional. The first run downloads Maven (~10 MB) and dependencies (~80 MB), so allow a couple of minutes; later starts take a few seconds. The wrapper is the script-only variant, so it works even if the project path contains spaces.

### macOS / Linux

```bash
./mvnw spring-boot:run
```

### Docker

```bash
docker build -t hopsettle .
docker run --rm -p 8080:8080 hopsettle
```

The image runs as a non-root user and disables the H2 console by default (pass `-e H2_CONSOLE=true` to enable it). Pass `-e PORT=9090` to change the port.

### Open the dashboard

When the log shows `Started HopSettleApplication in X.XXX seconds`, open **http://localhost:8080**.

### Stop the server

`Ctrl+C` in the terminal.

### Run the tests

```powershell
.\mvnw.cmd test
```

The key test is `IdempotencyConcurrencyTest`: three threads deliver the same packet at the same moment, and the test asserts that exactly one settles.

---

## The dashboard

A single self-contained page (no CDNs or web fonts, so it also works offline):

- **Stats row**: settled volume, packets currently in the mesh, duplicates blocked, invalid packets rejected, insufficient-funds rejections, and the number of hashes in the idempotency cache.
- **Compose payment**: sender and receiver loaded from the accounts table, quick-amount chips and a PIN field. API validation errors appear next to the field they belong to.
- **Pipeline**: the three demo steps (Inject, Gossip, Upload) with the next suggested step highlighted.
- **Mesh network**: an animated map with offline phones in the *basement* zone, the bridge phone in the *street / 4G* zone and the backend on the right. Packets visibly fly between phones on each gossip round and up to the backend on upload. Chips under the map list each packet, how many phones hold it, its TTL, and whether it has been delivered.
- **Attack lab**: *Replay* re-uploads a packet that was already delivered (expected: duplicate). *Forge* posts random bytes to the ingest API (expected: invalid). *Reset* clears the phones and the idempotency cache.
- **Accounts**, **Activity feed** and **Transaction ledger**. The ledger shows status, hop count, delivering bridge and the time between the sender signing the payment and the backend settling it.
- **Light and dark themes**: follows the OS setting, with a toggle in the top bar.
- The top bar also shows the **server key fingerprint** (it changes on every restart) and a live connection indicator.

---

## The demo flow, step by step

The seed data is four accounts (Alice ₹5,000, Bob ₹1,000, Carol ₹2,500, Dave ₹500) and five simulated phones: `phone-alice`, `phone-stranger1`, `phone-stranger2`, `phone-stranger3` (all offline) and `phone-bridge` (the only one with internet).

### Step 1: Compose a payment

Choose sender, receiver, amount and PIN, then click **Encrypt & inject into mesh**.

What happens on the backend (`POST /api/demo/send`):

1. The request is validated: amount ₹0.01–₹1,00,000, PIN 4–6 digits, sender ≠ receiver, both accounts exist.
2. The server plays the role of the sender's phone (`DemoService.createPacket`). It builds a `PaymentInstruction` containing sender, receiver, amount, a SHA-256 hash of the PIN, a random **nonce** (UUID) and **`signedAt`** (current time).
3. It encrypts that instruction with the server's public key using hybrid encryption (explained [below](#problem-1-untrusted-carriers)).
4. It wraps the ciphertext in a `MeshPacket` with a new `packetId`, `createdAt` and **TTL 5**.
5. It places the packet on `phone-alice`. (The demo always injects at `phone-alice`, whichever account is the sender.)

Result: `phone-alice` holds one packet.

### Step 2: Gossip

Click **Run round** in the Pipeline card.

`MeshSimulatorService.gossipOnce()` first takes a snapshot of what every phone holds. Then, for every packet with TTL > 0, the holder gives a copy with **TTL − 1** to every phone that doesn't already have that `packetId`. In the simulator every phone is within "Bluetooth range" of every other.

- **After round 1:** all five phones hold the packet. `phone-alice` still has TTL 5; the four new copies have TTL 4.
- **Round 2 and later:** nothing is copied, because every phone already has the packet (phones dedupe by `packetId`). The dashboard reports "nothing new to share".

In the real world this happens on its own as people walk past each other.

### Step 3: Upload

Click **Upload**.

This simulates `phone-bridge` walking outside and getting 4G. Every packet held by a phone with internet is POSTed to the ingestion pipeline, in parallel. For each packet, `BridgeIngestionService.ingest()` runs:

1. **Hash** the ciphertext with SHA-256.
2. **Claim** the hash in the idempotency cache. If it was already claimed → `DUPLICATE_DROPPED`, stop.
3. **Decrypt** with the server's private key. If decryption fails (tampered, forged, wrong key) → `INVALID` / `decryption_failed`, stop.
4. **Freshness check**: reject if `signedAt` is more than 24 hours old (`stale_packet`) or more than 5 minutes in the future (`future_dated`).
5. **Settle** in one database transaction: debit the sender, credit the receiver, write a ledger row. If the sender lacks funds, a `REJECTED` ledger row is written and no money moves.

Watch the **Accounts** panel (balances change) and the **Transaction ledger** (a new row appears).

### Step 4: Show idempotency and attack resistance

- **Replay:** after a payment settles, click **Replay** in the Attack lab. The bridge uploads the same packet again. The backend answers `DUPLICATE_DROPPED`, the *Duplicates blocked* counter rises, and no money moves.
- **Forge:** click **Forge**. A packet of random bytes is POSTed directly to `/api/bridge/ingest` and rejected as `INVALID` (`decryption_failed`).
- **Insufficient funds:** send ₹99,999 from Dave (balance ₹500), then gossip and upload. The ledger records `REJECTED` and both balances stay the same.

The **simultaneous** duplicate case (several bridges uploading at the same instant) is proven by a test:

```powershell
.\mvnw.cmd test "-Dtest=IdempotencyConcurrencyTest#singlePacketDeliveredByThreeBridgesSettlesExactlyOnce"
```

It creates one packet, releases three threads at once into `BridgeIngestionService.ingest()`, and verifies exactly one `SETTLED`, two `DUPLICATE_DROPPED`, and a single debit of the sender.

---

## Architecture

```
┌─────────────────────────────────────────────────────────────────────────┐
│                         SENDER PHONE (offline)                          │
│  PaymentInstruction { sender, receiver, amount, pinHash, nonce, time }  │
│              │                                                          │
│              ▼ encrypt with server's RSA public key                     │
│   MeshPacket { packetId, ttl, createdAt, ciphertext }                   │
└──────────────────────────────────────┬──────────────────────────────────┘
                                       │ Bluetooth gossip
                                       ▼
        ┌─────────┐  hop   ┌─────────┐  hop   ┌─────────┐
        │stranger1│ ─────▶ │stranger2│ ─────▶ │ bridge  │ ◀── walks outside
        └─────────┘        └─────────┘        └────┬────┘     gets 4G
                                                   │
                                                   ▼ HTTPS POST
┌─────────────────────────────────────────────────────────────────────────┐
│                     SPRING BOOT BACKEND (this project)                  │
│                                                                         │
│  /api/bridge/ingest                                                     │
│       │                                                                 │
│       ▼                                                                 │
│  [1] hash ciphertext (SHA-256)                                          │
│       │                                                                 │
│       ▼                                                                 │
│  [2] IdempotencyService.claim(hash)  ◀── atomic putIfAbsent (≈ Redis    │
│       │                                  SETNX). Duplicates rejected    │
│       │                                  here, before any work.         │
│       ▼                                                                 │
│  [3] HybridCryptoService.decrypt(ciphertext)                            │
│       │       (RSA-OAEP unwraps AES key, AES-GCM decrypts payload       │
│       │        AND verifies the auth tag — tampering = exception)       │
│       ▼                                                                 │
│  [4] Freshness check: signedAt within last 24h                          │
│       │                                                                 │
│       ▼                                                                 │
│  [5] SettlementService.settle()                                         │
│       @Transactional: debit sender, credit receiver, write ledger       │
│       @Version on Account = optimistic locking (defense in depth)       │
└─────────────────────────────────────────────────────────────────────────┘
```

**Layers in the code:**

- **HTTP layer** (`controller/`): validates input, calls services, shapes JSON, and turns errors into a uniform format.
- **Pipeline** (`BridgeIngestionService`): the five steps above, in order.
- **Crypto** (`crypto/`): key generation and hybrid encrypt/decrypt.
- **Idempotency** (`IdempotencyService`): the atomic claim, with eviction of hashes older than 24 hours every 60 seconds.
- **Settlement** (`SettlementService`): the only code that changes balances.
- **Simulation** (`MeshSimulatorService`, `VirtualDevice`, `DemoService`): stands in for real phones.

---

## The three hard problems and how they're solved

### Problem 1: Untrusted carriers

A stranger's phone is carrying your payment. How do you stop them reading the amount or changing it?

**Solution: hybrid encryption (RSA-OAEP + AES-256-GCM).**

The sender encrypts with the **server's public key**. Only the server holds the matching private key, so every phone in between sees an opaque blob.

RSA alone can't do it: a 2048-bit key with OAEP-SHA256 encrypts at most ~190 bytes, and the JSON payload is bigger. So the standard hybrid pattern is used:

1. Generate a fresh random **AES-256 key** for this one packet.
2. Encrypt the JSON with **AES-256-GCM** using a random 12-byte IV. This is fast and authenticated.
3. Encrypt only the AES key with **RSA-OAEP (SHA-256)**.
4. Concatenate and base64-encode: `[256 B RSA-encrypted AES key][12 B IV][AES ciphertext + 16 B GCM tag]`.

The server reverses it: RSA-decrypt the AES key, then AES-GCM-decrypt the payload.

**Why GCM specifically?** GCM produces an authentication tag over the ciphertext. If any carrier flips even one bit, the tag check fails and decryption throws an exception, so the server never processes altered data. (The same applies to the RSA block: altering it makes OAEP unwrapping fail.)

This "encrypt the data with a symmetric key, encrypt that key with the recipient's public key" pattern is the same idea used by PGP and S/MIME. See `HybridCryptoService.java`.

**Note:** the outer `MeshPacket` fields (`packetId`, `ttl`, `createdAt`) are *not* encrypted or authenticated. Phones need to read them for routing, which is why the server never trusts them for anything important.

### Problem 2: The duplicate storm

Three bridge phones hold the same packet, walk outside at the same moment, and all POST it within milliseconds. Processed naively, the sender would be debited ₹1,500 instead of ₹500.

**Solution: an atomic compare-and-set on the ciphertext hash.**

The first thing the server does with an incoming packet is compute `SHA-256(ciphertext)` and try to claim it:

```java
// IdempotencyService.java
Instant prev = seen.putIfAbsent(packetHash, now);
return prev == null;  // true = first claimer, false = duplicate
```

`ConcurrentHashMap.putIfAbsent` is atomic. However many threads call it at once, exactly one gets `null` back (the first claimer) and the rest see the existing entry. Only the first claimer goes on to decrypt and settle; the others return `DUPLICATE_DROPPED` immediately.

**Why hash the ciphertext, rather than `packetId` or the decrypted content?**

- **Not `packetId`:** it travels in plain view, so a malicious relay could give two copies of the same payment different IDs.
- **Not the decrypted content:** that would require running expensive RSA decryption on every duplicate first. Dedupe happens *before* the costly work.
- **The ciphertext works** for *honest* carriers, because every copy in the mesh is a byte-for-byte copy of what the sender produced. Phones forward it; they never re-encrypt it. A genuinely new payment, even with the same amount and people, gets a new random AES key, IV and nonce, so its ciphertext and hash are different.

In production the `ConcurrentHashMap` would become Redis: `SET key NX EX 86400`. Same semantics, but shared across all server replicas.

**Defense in depth:** `transactions.packet_hash` has a unique index. If the cache layer ever failed and two settlements tried to write the same hash, the database would reject the second.

> **Known gap (Roadmap #2).** The hash is taken over the base64 **text**, not the decrypted bytes, and Java's `Base64` decoder accepts input whose `=` padding has been stripped. So a malicious relay can strip the padding: the altered string has a *different* SHA-256 (so neither the cache nor the unique index flags it) but decrypts to the *same* payment (so it settles again). That lets one payment settle twice, which breaks the exactly-once property against a hostile carrier. This was present in the original design. The fix is to hash the **decoded** bytes and add a unique constraint on the payload `nonce` (the one value a relay cannot change without breaking the GCM tag). The planned fix is tracked in the Roadmap.

### Problem 3: Replay attacks

Someone who captured a ciphertext weeks ago could try to resend it later.

**Solution: two layers.**

1. **Freshness.** `signedAt` (epoch milliseconds) is *inside* the encrypted payload, so it can't be changed without breaking the GCM tag. The server rejects packets older than 24 hours (configurable via `hopsettle.packet-max-age-seconds`) and packets dated more than 5 minutes in the future.
2. **Idempotency.** Within the 24-hour window, a replay is byte-identical to the original, so its hash is already claimed and it is dropped as a duplicate. The cache remembers hashes for 24 hours (`hopsettle.idempotency-ttl-seconds`), which matches the freshness window, so there is no gap.

The **nonce** in the payload ensures that two *legitimate* identical payments (Alice sends Bob ₹100 twice) are distinct payments with distinct ciphertexts, so both settle.

See `BridgeIngestionService.java` for the freshness check.

---

## File-by-file walkthrough

```
hopsettle/
├── pom.xml                                  Maven build: Spring Boot 3.3, Java 17
├── mvnw, mvnw.cmd, .mvn/                    Maven wrapper (no Maven install needed)
├── Dockerfile, .dockerignore                Container build (multi-stage, non-root user)
├── .github/workflows/ci.yml                 GitHub Actions: build + test on every push/PR
├── .gitattributes                           Keeps script line endings correct across OSes
├── README.md                                This file
└── src/main/
    ├── resources/
    │   ├── application.properties           H2 in-memory DB, port, actuator, time windows
    │   └── templates/dashboard.html         The interactive dashboard (HTML + CSS + JS)
    └── java/com/demo/hopsettle/
        ├── HopSettleApplication.java        Spring Boot entry point
        │
        ├── model/                           ── Domain layer
        │   ├── Account.java                 JPA entity. @Version = optimistic locking
        │   ├── AccountRepository.java       Spring Data JPA repository
        │   ├── Transaction.java             Ledger row. Unique index on packetHash
        │   ├── TransactionRepository.java   Repository + aggregate queries for stats
        │   ├── MeshPacket.java              Wire format. Outer fields readable, ciphertext opaque
        │   └── PaymentInstruction.java      Decrypted payload (sender, receiver, amount, nonce, time)
        │
        ├── crypto/                          ── Cryptography layer
        │   ├── ServerKeyHolder.java         Generates the RSA-2048 key pair at startup
        │   └── HybridCryptoService.java     RSA-OAEP + AES-256-GCM encrypt/decrypt, ciphertext hash
        │
        ├── service/                         ── Business logic
        │   ├── DemoService.java             Seeds accounts; plays the sender's phone
        │   ├── VirtualDevice.java           One simulated phone
        │   ├── MeshSimulatorService.java    Gossip protocol across the simulated phones
        │   ├── IdempotencyService.java      Atomic claim (in-memory equivalent of Redis SETNX)
        │   ├── SettlementService.java       @Transactional debit + credit + ledger insert
        │   └── BridgeIngestionService.java  The pipeline: hash → claim → decrypt → freshness → settle
        │
        ├── controller/                      ── HTTP layer
        │   ├── ApiController.java           REST endpoints + request validation
        │   ├── GlobalExceptionHandler.java  Uniform JSON error responses
        │   └── DashboardController.java     Serves the dashboard at /
        │
        ├── metrics/
        │   └── IngestMetrics.java           Counts upload outcomes for /api/stats
        │
        └── config/
            └── AppConfig.java               @EnableScheduling (for cache eviction)

src/test/java/com/demo/hopsettle/
├── IdempotencyConcurrencyTest.java          Three-bridges-at-once test, tamper test, crypto round trip
└── ApiControllerTest.java                   HTTP-level tests: validation, full flow, rejection paths
```

---

## API reference

| Method | Path | What it does |
|---|---|---|
| GET | `/` | Dashboard |
| GET | `/api/server-key` | Server's RSA public key (base64) and its fingerprint |
| GET | `/api/info` | App name, version, server-key fingerprint |
| GET | `/api/stats` | Ledger totals, packets in the mesh, upload-outcome counters |
| GET | `/api/accounts` | All accounts and balances |
| GET | `/api/transactions` | Latest 20 ledger rows |
| GET | `/api/mesh/state` | Every simulated phone, its packets and their TTLs |
| POST | `/api/demo/send` | Play the sender's phone: encrypt and inject a packet |
| POST | `/api/mesh/gossip` | Run one gossip round |
| POST | `/api/mesh/flush` | Phones with internet upload everything they hold (in parallel) |
| POST | `/api/mesh/reset` | Empty all phones and clear the idempotency cache (ledger is kept) |
| POST | `/api/bridge/ingest` | **The real ingestion endpoint** that bridge phones POST to |
| GET | `/actuator/health` | Health check (`{"status":"UP"}`) |
| GET | `/h2-console` | Browse the in-memory database |

H2 console login: JDBC URL `jdbc:h2:mem:hopsettle`, username `sa`, empty password.

### `POST /api/demo/send`

```json
{ "senderVpa": "alice@demo", "receiverVpa": "bob@demo", "amount": 500, "pin": "1234" }
```

Rules: `amount` ₹0.01–₹1,00,000 with at most 2 decimals; `pin` 4–6 digits; sender and receiver must be different, existing accounts. Optional: `ttl` (1–10, default 5) and `startDevice` (default `phone-alice`).

### `POST /api/bridge/ingest`

```http
POST /api/bridge/ingest
Content-Type: application/json
X-Bridge-Node-Id: phone-bridge-42
X-Hop-Count: 3

{
  "packetId": "550e8400-e29b-41d4-a716-446655440000",
  "ttl": 2,
  "createdAt": 1730000000000,
  "ciphertext": "base64-encoded-RSA-and-AES-blob"
}
```

Response:

```json
{
  "outcome": "SETTLED",          // or "DUPLICATE_DROPPED" or "INVALID"
  "packetHash": "a3f8c9...",
  "reason": null,                // set on INVALID: decryption_failed, stale_packet, future_dated, internal_error
  "transactionId": 42            // set when a ledger row was written
}
```

### Error format

Every API error has the same shape. Validation errors add a per-field map:

```json
{
  "error": "validation_failed",
  "message": "Request has invalid fields",
  "fields": { "amount": "amount must be at least ₹0.01", "pin": "PIN must be 4 to 6 digits" },
  "timestamp": "2026-12-01T16:35:57.012Z"
}
```

Other `error` codes: `malformed_json`, `bad_request` (e.g. unknown account or device), `bad_parameter`, `method_not_allowed`, `not_found`, `internal_error`.

---

## Tests

```powershell
.\mvnw.cmd test
```

14 tests, all passing.

**`IdempotencyConcurrencyTest`** (service level):

- **`encryptDecryptRoundTrip`**: hybrid encryption followed by decryption returns the original payment.
- **`tamperedCiphertextIsRejected`**: one character of the ciphertext is changed; the pipeline returns `INVALID` instead of crashing or settling.
- **`singlePacketDeliveredByThreeBridgesSettlesExactlyOnce`**: the headline test. One packet, three threads released at the same instant. Asserts exactly one `SETTLED`, two `DUPLICATE_DROPPED`, and that the balances moved by the amount exactly once.

**`ApiControllerTest`** (through the HTTP layer with MockMvc):

- **Validation:** invalid amount/PIN, paying yourself, unknown account, malformed JSON, and ingest without a ciphertext all return `400` in the error format above.
- **Full flow:** send → gossip → upload settles once; a second upload is `DUPLICATE_DROPPED`; the receiver's balance moves exactly once; `/api/stats` counters reflect both.
- **Rejection paths:** random bytes → `INVALID` / `decryption_failed`; a packet signed two days ago → `INVALID` / `stale_packet`; insufficient funds → a `REJECTED` ledger row with no money moved.
- **Service endpoints:** `/api/info`, `/actuator/health` and the dashboard respond.

CI (`.github/workflows/ci.yml`) runs the full suite on every push and pull request.

---

## Recent changes

Improvements made around the core payment logic. The encryption, idempotency, settlement and gossip code is unchanged.

**Project**
- Renamed the project to **HopSettle**: Maven artifact, Java package `com.demo.hopsettle`, main class `HopSettleApplication`, database name and config keys (`hopsettle.*`).

**Dashboard (complete redesign)**
- New layout: stats row, compose form, guided pipeline, animated mesh map, attack lab, accounts, activity feed, ledger.
- Animated packet movement for gossip and uploads; per-packet TTL and delivery status.
- *Replay* and *Forge* buttons to demonstrate duplicate and forgery rejection live.
- Field-level validation messages, toast notifications, light/dark theme, works fully offline.
- Shows the true ledger status for insufficient-funds payments (see roadmap item 4).

**API**
- Request validation on `/api/demo/send` and `/api/bridge/ingest` (previously, bad input caused 500 errors).
- `GlobalExceptionHandler`: one JSON error format for every failure.
- New endpoints: `/api/info`, `/api/stats`, `/actuator/health`. `/api/mesh/state` now includes each packet's TTL. Existing response fields are unchanged.
- `IngestMetrics`: counts upload outcomes, since duplicates and invalid packets never reach the ledger.

**Configuration and tooling**
- Port and H2 console configurable via `PORT` and `H2_CONSOLE` environment variables; disabled open-in-view; removed deprecated settings.
- Maven wrapper replaced with the script-only variant (fixes failures when the path contains spaces).
- Added `Dockerfile`, `.dockerignore`, GitHub Actions CI and `.gitattributes`.

**Tests**
- Added `ApiControllerTest` (11 tests), bringing the suite from 3 to 14.

---

## Simulated vs. production

HopSettle is a learning project. The cryptography and idempotency logic are the same shape a real system would use; the surrounding infrastructure is simplified. Moving to production would mean swapping these pieces:

| In this project | In production |
|---|---|
| H2 in-memory database | PostgreSQL / MySQL with replicas |
| `ConcurrentHashMap` for idempotency | Redis with `SET NX EX` |
| RSA key pair generated at every startup | Private key in an HSM / KMS (AWS KMS, HashiCorp Vault); public key distributed to devices |
| Server-side `DemoService.createPacket()` | The same logic running on the phone (Android/Kotlin) |
| Software-simulated mesh (`MeshSimulatorService`) | Real BLE GATT or Wi-Fi Direct between phones |
| A local ledger | Integration with NPCI / a bank's core system |
| No authentication on `/api/bridge/ingest` | Mutual TLS or signed bridge-node certificates |
| Accounts seeded at startup | Real KYC'd users, real VPAs, PIN verified by the bank |
| H2 console enabled | Disabled |
| No rate limiting | Per-bridge rate limits, per-sender velocity checks |
| Console logs | Structured logs to a SIEM, alerts on spikes in `INVALID` |

---

## Limitations of the concept

These are not code bugs. They come from the premise itself: "no internet anywhere in the chain at the time of payment".

1. **The receiver can't verify the sender has the funds.** When the sender shows "₹500 sent", it is effectively an IOU, not a settled payment. If the account is short when the packet finally arrives, settlement is `REJECTED` and the receiver has no recourse. *This is why the real UPI Lite uses a pre-funded, hardware-backed wallet:* it gives offline proof that the funds exist.
2. **A sender can double-spend offline.** With ₹500 in the account, someone could pay Bob in one basement and Carol in another. Whichever packet reaches the backend first settles; the other is `REJECTED`. Same root cause as #1.
3. **Real Bluetooth meshes are hard.** Android has heavily throttled background BLE since Android 8, and iOS restricts peripheral mode. Getting two strangers' phones to connect reliably with the app in the background is difficult and power-hungry. This project sidesteps that by simulating the mesh.
4. **Privacy and liability.** Strangers carry your encrypted payment. They can't read it, but its existence is metadata, and a real deployment would need to consider regulatory disclosure and what happens if a carrier's device is seized.

---

## Roadmap

### Known issues in the core logic (planned fixes)

These were found during review and are deliberately left for separate, focused changes because they alter how payments are processed.

| # | Issue | Where | Planned fix |
|---|---|---|---|
| 1 | **No sender authentication.** Anyone with the public key (served at `/api/server-key`) can create a valid payment *from any account*. Encryption hides content but doesn't prove who sent it. `pinHash` is never checked. | `BridgeIngestionService`, `PaymentInstruction` | Give each phone its own signing key (Ed25519/ECDSA), registered with the server. The sender signs each payment; the server verifies the signature before settling. |
| 2 | **Re-encoding can bypass dedupe.** The hash is taken over the base64 *text*. Java's decoder accepts missing `=` padding, so a relay could strip it, producing a new hash for the same payment. | `HybridCryptoService.hashCiphertext`, `Transaction` | Add a unique constraint on the payment's `nonce`; hash the decoded bytes. |
| 3 | **A failed settlement can lose a payment.** The hash is claimed *before* settlement. If settlement fails for a temporary reason (database error, optimistic-lock conflict), the claim stays and every later copy is dropped as a duplicate. | `BridgeIngestionService`, `IdempotencyService` | Release the claim on retryable failures; map database unique-key violations to `DUPLICATE_DROPPED`. |
| 4 | **Insufficient funds reports `SETTLED`.** The ingest response says `SETTLED` even though the ledger row is `REJECTED`. The dashboard works around this by reading the ledger. | `BridgeIngestionService.ingest` | Return a distinct `REJECTED` outcome. |
| 5 | **Weak PIN protection.** An unsalted SHA-256 of a 4–6 digit PIN can be reversed in milliseconds. | `DemoService` | Verify the PIN with the bank, or use a salted slow KDF, or remove it. |
| 6 | **New RSA key on every restart**, so packets still in the mesh can no longer be decrypted. | `ServerKeyHolder` | Load the key from a keystore (HSM/KMS in production). |
| 7 | **Packets stay in the mesh forever** and are re-uploaded on every upload. | `MeshSimulatorService` | Send signed settlement receipts back through the mesh so phones delete settled packets. |
| 8 | **Hop count is computed as `5 − ttl`** (assumes the default TTL), and the `X-Hop-Count` header is trusted. | `ApiController.meshFlush`, `/api/bridge/ingest` | Carry the original TTL / hop count inside the packet. |

### Planned features

- **Offline spending allowance** (UPI-Lite style): a server-signed spending cap per device, so receivers can check offline that the sender is within their limit. This addresses limitations #1 and #2.
- **Realistic mesh topology:** phones placed on a map with a Bluetooth range and movement, so multi-hop routing actually occurs.
- **Multiple bridge phones** by default, to show simultaneous duplicate uploads live on the dashboard.
- **Production profiles:** PostgreSQL for the ledger and Redis for idempotency.
- **Persistent server key** and key rotation.

---

## Troubleshooting

**`java: command not found`** — Install JDK 17+. On Windows: `winget install EclipseAdoptium.Temurin.17.JDK`, or download from adoptium.net.

**Port 8080 already in use** — Start with a different port: set the `PORT` environment variable (e.g. `$env:PORT=9090` in PowerShell), or change `server.port` in `application.properties`.

**First `mvnw.cmd` run takes a long time** — It is downloading Maven (~10 MB) and dependencies (~80 MB). Allow 2–3 minutes; later starts take ~5 seconds.

**`mvnw.cmd : The term 'mvnw.cmd' is not recognized`** — In PowerShell, prefix it with `.\`: `.\mvnw.cmd spring-boot:run`.

**Dashboard shows "Server unreachable"** — The backend stopped or restarted. Restart it. A restart wipes the in-memory database and generates a new RSA key (the fingerprint in the top bar changes).

**Tests fail intermittently** — The concurrency test depends on timing. If it fails once, re-run it; if it fails consistently, keep the full failure output for investigation.

---

## License

Learning project; no license specified.
