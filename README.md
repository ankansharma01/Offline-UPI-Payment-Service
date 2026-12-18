# UPI Without Internet

Interactive Spring Boot simulator for offline UPI-style payments. Follow encrypted packets across a virtual mesh, watch relays drop duplicates, and see whether a payment reaches the bridge before time runs out.

**Java 17** · **Spring Boot 3.3.5** · **Thymeleaf** · **Spring Data JPA** · **H2**

> [!IMPORTANT]
> This is an educational simulation. All phones, balances and payments are fictional. The app runs locally without Bluetooth hardware or a bank connection. Use only dummy PINs. It does not connect to UPI or move real money.

[Quick start](#quick-start) · [Try the demo](#try-the-demo) · [Routing](#how-routing-works) · [Encryption](#what-travels-in-a-packet) · [API](#api-reference) · [Tests](#tests) · [Deployment](#deployment-notes)

## Quick start

Install a JDK with Java 17 or newer. The Maven Wrapper downloads Maven and dependencies on the first run. H2 runs inside the application.

```sh
git clone https://github.com/ankansharma01/Offline-UPI-Payment-Service.git
cd Offline-UPI-Payment-Service
```

| Task | Windows PowerShell | macOS or Linux |
| --- | --- | --- |
| Start the app | `.\mvnw.cmd spring-boot:run` | `sh ./mvnw spring-boot:run` |
| Run tests | `.\mvnw.cmd test` | `sh ./mvnw test` |
| Build the JAR | `.\mvnw.cmd package` | `sh ./mvnw package` |

If Maven is already installed, you can also use `mvn spring-boot:run`. Open **[localhost:8080](http://localhost:8080/)** in one browser tab. Press `Ctrl+C` in the terminal to stop the server.

## Try the demo

1. Choose **Alice** as the sender and **Bob** as the recipient. Enter **₹500**, select **Pay**, enter four dummy digits and confirm.
2. Watch the sender choose two neighbors. A purple envelope shows a transmission. A green check means the receiver accepted its first copy. A red cross means it recognized the packet ID and dropped the extra copy.
3. Open **Transfer history** to see senders, receivers, remaining hops and duplicate decisions. **Nearby phones per device** lists each phone's possible peers.
4. Check the ledger. On a successful first run, Alice's balance falls from ₹5,000 to ₹4,500 and Bob's rises from ₹1,000 to ₹1,500. If the packet misses the bridge, try **Reset mesh** to generate a new layout.

The browser drives forwarding. Keep the tab visible and use one dashboard at a time. Multiple tabs share the same simulation and can advance it independently.

### Experiments

| Try this | What to look for |
| --- | --- |
| Inspect two arrivals at the same phone | Use **Previous**, **Next arrival** or **Replay**. The caption explains which copy arrived first. Playback sends no packets. |
| Advance one hop at a time | Select **Pause**, then **Next round**. **Resume** restarts automatic rounds. |
| Retry a settled payment | Select **Retry upload**. The bridge resubmits its retained packets. Check that the same encrypted packet does not cause another debit. |
| Trigger a timeout | If the first hop misses the bridge, pause immediately and wait for the 30-second deadline. The sending dashboard shows **Payment failed**. |
| Try insufficient funds | On a fresh start, send ₹600 from Dave, who has ₹500. If the packet reaches the bridge, the ledger records a rejection and balances stay unchanged. |

**Reset mesh** clears packet copies, remembered IDs, delivery timers, round history and the backend duplicate cache. It keeps balances and ledger entries. Restarting the server resets the entire demo.

## How routing works

The simulator creates a connected layout with **17 virtual phones**. One acts as the sender, 15 act as offline relays and one is an online bridge. The recipient is a demo account. Its phone does not need to be a relay or the bridge.

```mermaid
flowchart LR
    S[Sender] --> R1[Relay 1]
    S --> R2[Relay 2]
    R1 -->|First copy| R3[Relay 3]
    R2 -.->|Duplicate dropped| R3
    R1 --> R4[Relay 4]
    R2 --> R5[Relay 5]
    R3 --> B[Online bridge]
    B -->|First arrival| I[Backend checks]
    I --> L[(Demo ledger)]
```

This example shows selected paths. The simulator randomizes the layout, peer choices and arrival order.

| Setting | Behavior |
| --- | --- |
| Range | Phones within 190 map units are neighbors. The sender starts with three or four. |
| Fanout | Each holder randomly chooses two neighbors, excluding the phone that sent its first copy. Relays choose independently and may pick the same destination. |
| Timing | The first hop happens immediately. The dashboard requests another round every five seconds while active. New receivers wait until the next round to forward. |
| Hop limit | Each copy starts with a budget of five hops. Each transmission subtracts one. A bridge can accept a copy with zero hops remaining. |
| Delivery deadline | Each payment has 30 seconds to reach the bridge. Pausing, replaying or hiding the tab does not pause this deadline. |

A phone releases its payload after forwarding and remembers the packet ID until reset. It drops later copies even if it no longer holds the original. The bridge automatically submits only the first copy. Other relays receive no acknowledgement, so they can continue forwarding after settlement.

### Why delivery can fail

A connected map guarantees a path exists. Random choices may never follow that path. If the bridge has received no copy by the deadline, the server removes any undelivered copies and reports the reason.

- **Hop limit reached** — the remaining copies have no hops left.
- **All copies dropped** — every final transmission went to a phone that had already seen the packet.
- **Time ran out** — some copies still had hops left when the deadline passed.

The deadline applies to mesh delivery. Once the bridge receives a packet, the backend separately decides whether to settle or reject the payment. The ledger is the source of truth for balances.

## What travels in a packet

The dashboard sends the demo payment details to Spring Boot. [DemoService](src/main/java/com/demo/upimesh/service/DemoService.java) simulates the sender and creates the encrypted packet on the server.

| Field | What relays see |
| --- | --- |
| `packetId` | A UUID used for local duplicate detection |
| `ttl` | The remaining hop count for this copy |
| `createdAt` | The creation time in epoch milliseconds |
| `ciphertext` | A Base64 string that relays copy unchanged |

[HybridCryptoService](src/main/java/com/demo/upimesh/crypto/HybridCryptoService.java) generates a fresh AES-256 key per payment. AES-GCM encrypts the sender and recipient addresses, amount, dummy PIN hash, nonce and timestamp. RSA-2048 OAEP with SHA-256 encrypts the AES key using the server's public key.

```text
Base64(
  encrypted AES key  |  GCM IV    |  encrypted instruction  |  authentication tag
  256 bytes          |  12 bytes  |  variable length        |  16 bytes
)
```

The encrypted AES key travels with the packet. The RSA private key stays on the server. Relays never need to decrypt or re-encrypt the payment. The outer routing fields are visible and are outside the authenticated payload.

### How the backend handles duplicates

1. [BridgeIngestionService](src/main/java/com/demo/upimesh/service/BridgeIngestionService.java) hashes the Base64 ciphertext string with SHA-256.
2. [IdempotencyService](src/main/java/com/demo/upimesh/service/IdempotencyService.java) atomically claims the hash in a process-local cache. Concurrent copies of the same encrypted packet compete for one claim.
3. The server unwraps the AES key, verifies the GCM tag, decrypts the instruction and checks its age. The default maximum age is 24 hours. This check is separate from the 30-second simulation deadline.
4. [SettlementService](src/main/java/com/demo/upimesh/service/SettlementService.java) checks available funds and records the result in H2. The ledger has a unique constraint on the packet hash.

**Retry upload** repeats the same ciphertext. **Pay** creates a new instruction and a fresh encryption key. Two separately confirmed payments for the same amount can both settle.

## API reference

The [dashboard](src/main/resources/templates/dashboard.html) is served at `/`. The [REST controller](src/main/java/com/demo/upimesh/controller/ApiController.java) exposes the following endpoints.

| Method | Path | Purpose |
| --- | --- | --- |
| GET | `/api/mesh/state` | Inspect phones, neighbors, delivery deadlines and the last ten rounds |
| GET | `/api/accounts` | List demo accounts and balances |
| GET | `/api/transactions` | Read the 20 most recent ledger entries |
| GET | `/api/server-key` | Read the server's Base64-encoded RSA public key |
| POST | `/api/demo/send` | Encrypt a demo instruction and send its first hop |
| POST | `/api/mesh/gossip` | Advance pending packets by one round |
| POST | `/api/mesh/flush` | Retry uploads of packets held by the bridge |
| POST | `/api/mesh/reset` | Clear the mesh and duplicate cache and reshuffle the phones |
| POST | `/api/bridge/ingest` | Submit a complete encrypted packet directly to the ingestion service |

### Send a demo payment from PowerShell

```powershell
$api = 'http://localhost:8080/api'
$payment = @{
    senderVpa = 'alice@demo'
    receiverVpa = 'bob@demo'
    amount = 500
    pin = '1234'
    ttl = 5
    startDevice = 'phone-alice'
} | ConvertTo-Json

Invoke-RestMethod -Method Post -Uri "$api/demo/send" -ContentType 'application/json' -Body $payment
Invoke-RestMethod -Uri "$api/mesh/state"
```

Without an active dashboard, call `POST /api/mesh/gossip` to advance each subsequent round. Use `GET /api/transactions` to check the result.

## Tests

Run `mvn test` or the wrapper command from [Quick start](#quick-start).

- [MeshSimulatorServiceTest](src/test/java/com/demo/upimesh/MeshSimulatorServiceTest.java) covers range, independent forwarding, duplicate arrivals at relays and the bridge, hop limits, deadlines, reset and concurrent payment progress.
- [IdempotencyConcurrencyTest](src/test/java/com/demo/upimesh/IdempotencyConcurrencyTest.java) checks encryption round trips, tamper rejection and three simultaneous submissions of one packet. It verifies one settlement, two duplicate responses and a single balance change.

## Deployment notes

The dashboard and API run in one Spring Boot process. After packaging, run the application with the H2 console disabled.

```sh
java -jar target/upi-offline-mesh-0.0.1-SNAPSHOT.jar --spring.h2.console.enabled=false
```

For a private demo, use one application instance. The database, mesh, duplicate cache and RSA key pair live in memory. A restart discards them. Multiple instances maintain separate state, and everyone using one instance shares its accounts and simulation.

The [default configuration](src/main/resources/application.properties) enables the H2 console at `/h2-console`. The APIs have no access control. Keep the demo private and restrict access before hosting it.

## Scope and limitations

- The simulator models peer selection and complete packet delivery in software. It does not scan for Bluetooth devices, transmit BLE advertisements or model radio loss.
- The server simulates the offline sender. The browser still needs a connection to the Spring Boot application.
- The demo hashes a dummy PIN but never verifies it. The timestamp named `signedAt` is not a digital signature. Encryption protects the payload without establishing who authorized the payment.
- Funds are checked at settlement. Sending a packet does not reserve funds or guarantee payment.

## Project origins

Ankan Sharma built this version on [Pratyush Narain's original UPI Without Internet demo](https://github.com/perryvegehan/UPI_Without_Internet). The original project provided the Spring Boot foundation, encryption and settlement logic. This version adds distance-based routing, independent relay decisions, animated packet replay, delivery deadlines and mesh tests.
