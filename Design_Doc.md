# Distributed Secure Messaging Service

**Design Document — v2.0 (Implementation-Ready) — March 2026**

> **Implementation note:** This document describes the target design.
> For a discussion of where the implementation diverges and why, see
> [DESIGN_NOTES.md](../DESIGN_NOTES.md).

Relay-Based Encrypted Routing with Delivery Guarantees, Replay Protection, and Partition Tolerance

---

## 1. Failure Model and Assumptions

This section defines the environmental constraints and fault tolerance guarantees under which the relay mesh operates. Any design change that weakens these assumptions must be flagged in review.

### 1.1 Network Model

- **Asynchronous network:** Messages between nodes may be arbitrarily delayed, reordered, duplicated, or lost. The protocol makes no assumption of FIFO delivery or bounded latency.

- **No Byzantine faults at relay layer:** Relay nodes follow the protocol faithfully. They may crash or become network-isolated (fail-stop), but they never fabricate, corrupt, or selectively drop messages. They are honest-but-curious: they may read metadata but cannot read plaintext.

- **Unreliable links:** Communication channels are best-effort UDP/TCP. The protocol tolerates temporary partitions and message loss without violating safety.

- **No synchronized clocks:** Timestamps are informational. Protocol correctness depends only on logical ordering (envelope_id, chain hash, fencing epochs). Clocks are used for TTL expiration and observability only.

### 1.2 Relay Failure Model

- **Crash-recovery:** A relay may halt at any point and restart with its durable storage (WAL) intact. In-memory state (Bloom filters, connection tables) is rebuilt from the WAL and the membership directory on recovery.

- **Single-node write per mailbox:** Each user’s mailbox is homed on exactly one relay (the “home relay”). There is no concurrent-writer conflict for a given mailbox. This is the core simplification that avoids per-message consensus.

- **Minority failure tolerance:** The directory Raft group (which manages user→relay mappings) consists of 2f+1 replicas and tolerates up to f failures. The relay mesh itself has no fixed quorum requirement; any relay can route to any other relay.

### 1.3 Client Assumptions

- **Unique client identity:** Every client holds an Ed25519 keypair. The SHA-256 hash of the public key is the client_id (32 bytes). Key generation happens on-device; the relay never sees private keys.

- **At-most-one active session per user:** A user may have one active connection to the relay mesh at a time. Multi-device fan-out is deferred (Section 9). If a second device connects, the first session is invalidated.

- **Client retry with dedup:** On timeout, the client retransmits the identical Envelope (same envelope_id). The relay mesh deduplicates via the Bloom filter. This makes retries safe and idempotent.

### 1.4 Adversarial Model

- **Network attacker:** Can observe, capture, delay, and re-inject any ciphertext envelope on the wire. Cannot decrypt (no access to key material).

- **Compromised relay:** Gains read access to metadata (sender_id, recipient_id, envelope_id, timestamps, envelope sizes). Cannot read plaintext. Cannot forge envelopes (authenticated encryption). Can drop envelopes, but this is detected by the E2E ACK protocol.

- **Client compromise out of scope:** If an attacker obtains the client’s private key, all security guarantees for that user are void. This is outside the relay-layer threat model.

## 2. Core Data Structures

This section defines the exact structures that each component maintains. Implementations should treat these as the authoritative schema.

### 2.1 Envelope (Wire Format)

Every message transiting the relay mesh is wrapped in an Envelope. Relays route Envelopes but never inspect the ciphertext field.

| **Field**    | **Type** | **Size** | **Description**                                                         |
|---------|--------|--------|---------------|
| version      | uint8    | 1 B      | Protocol version. Currently 0x01.                                       |
| envelope_id  | UUID v4  | 16 B     | Randomly generated. Globally unique. Used for dedup, ACKs, and tracing. |
| sender_id    | bytes    | 32 B     | SHA-256 hash of sender’s Ed25519 public key.                            |
| recipient_id | bytes    | 32 B     | SHA-256 hash of recipient’s Ed25519 public key.                         |
| timestamp    | uint64   | 8 B      | Sender’s wall-clock ms since epoch. Informational only.                 |
| ttl          | uint32   | 4 B      | Seconds until expiry. Default 2,592,000 (30 days).                      |
| nonce        | bytes    | 12 B     | ChaCha20-Poly1305 nonce. Never reused with the same key.               |
| ciphertext   | bytes    | variable | Encrypted payload (see 2.2). Max 256 KiB.                               |
| mac          | bytes    | 16 B     | Poly1305 authentication tag over all preceding fields.                  |

Total header overhead: 121 bytes. Maximum wire size: 121 + 262,144 = 262,265 bytes.

### 2.2 Plaintext Payload (Inside ciphertext)

After decryption, the client parses the following structure from the ciphertext field:

| **Field**  | **Type**        | **Description**                                                                                        |
|---------|--------|---------------|
| msg_type   | uint8           | 0x01 = text, 0x02 = media_ref, 0x03 = e2e_ack, 0x04 = read_receipt                                     |
| chain_hash | bytes(32)       | HMAC-SHA256(prev_chain_hash || plaintext_body). Enables conversation integrity and replay detection. |
| body       | bytes(variable) | The actual message content (UTF-8 text, media reference, or ACK payload).                              |

The chain_hash field links each message to its predecessor within a conversation. The initial chain_hash for a new conversation is HMAC-SHA256(shared_secret || "init").

### 2.3 Per-Relay State

Each relay node maintains the following state, partitioned into durable (survives crash) and volatile (rebuilt on recovery):

| **State**        | **Storage**       | **Description**                                                                                                                                                   |
|---------|-----------|---------------|
| wal              | Durable (disk)    | Write-ahead log of all envelopes received. Append-only. Entries keyed by (envelope_id). Used for crash recovery and replication.                                  |
| mailboxes        | Durable (disk)    | Per-user ordered log of envelopes awaiting client retrieval. Each entry: (seq, envelope_id, envelope_bytes, received_at). Seq is a per-mailbox monotonic counter. |
| outbound_spool   | Durable (disk)    | Queue of envelopes that could not be forwarded to the destination relay. Each entry: (envelope_id, dest_relay_id, envelope_bytes, next_retry_at, attempt_count).  |
| dedup_bloom      | Volatile (memory) | Bloom filter of recently seen envelope_ids. Rebuilt from WAL on startup. Sized for 10M entries with FPR < 0.1%. Uses 12 MiB per instance.                        |
| dedup_exact      | Volatile (memory) | Bounded LRU hash set of envelope_ids (last 1M). Consulted after a Bloom positive to eliminate false positives.                                                    |
| membership_view  | Volatile (memory) | SWIM protocol membership list: set of (relay_id, address, status, last_heartbeat_at). Refreshed via gossip.                                                       |
| directory_cache  | Volatile (memory) | Cached copy of the user→home_relay mapping from the Raft directory. Refreshed every 10s or on routing failure.                                                    |
| connection_table | Volatile (memory) | Map of currently connected clients: client_id → (websocket_handle, connected_at). Used for push delivery.                                                         |

### 2.4 Per-Client State

Each client maintains the following local state:

| **State**      | **Description**                                                                                  |
|---------|---------------|
| keypair        | Ed25519 signing key + X25519 key-agreement key (derived). Stored in device secure enclave.       |
| session_keys   | Map of recipient_id → (shared_secret, current_nonce_counter). One entry per active conversation. |
| chain_hashes   | Map of conversation_id → latest chain_hash. Used for HMAC chain verification.                    |
| pending_sends  | List of (envelope_id, envelope, retry_count, next_retry_at). Cleared when RELAY_ACK received.    |
| pending_acks   | Set of envelope_ids for which E2E ACK has not been received. Cleared on E2E ACK or TTL expiry.   |
| seen_ids       | Bounded set of received envelope_ids (last 100K). Used for client-side dedup.                    |
| mailbox_cursor | The sequence number of the last fetched mailbox entry. Used in GET /mailbox?after=<seq>.       |

## 3. Protocol Sketch

The protocol follows a store-and-forward design where each relay acts as both a router and a mailbox server. A stable home relay processes deliveries for its assigned users without coordination, skipping consensus entirely for message data.

### 3.1 Roles

Each relay node simultaneously fulfills two roles. Clients fulfill one:

| **Role**       | **Responsibility**                                                                                                                                                                                                                |
|--------|------------------|
| Router         | Accepts envelopes from clients or peer relays. Looks up the recipient’s home relay in the directory cache. Forwards the envelope or spools it locally if the destination is unreachable. Deduplicates via Bloom filter + LRU set. |
| Mailbox Server | Manages durable per-user mailboxes for users homed on this relay. Appends delivered envelopes, serves fetch requests, processes CLIENT_ACKs, and runs TTL expiration.                                                             |
| Client         | Encrypts and submits envelopes. Fetches from its home relay’s mailbox. Decrypts, verifies chain hashes, sends CLIENT_ACK and E2E ACK. Retransmits on timeout.                                                                     |

### 3.2 Message Types

The protocol uses the following message types, grouped by function:

**Client ↔ Relay**

| **Message** | **Direction**       | **Contents**                                                                             |
|-----------|-------------|------------|
| SUBMIT      | Client → Relay      | Sealed Envelope (full wire bytes).                                                       |
| RELAY_ACK   | Relay → Client      | envelope_id, relay_seq (monotonic per-relay counter confirming durable write to WAL).    |
| RELAY_NAK   | Relay → Client      | envelope_id, error_code (INVALID_MAC, OVERSIZED, TTL_EXPIRED, RATE_LIMITED).             |
| FETCH       | Client → Home Relay | client_id, mailbox_cursor (seq). Returns envelopes with seq > cursor, batch size ≤ 100. |
| FETCH_RESP  | Home Relay → Client | Array of (seq, envelope_bytes). Empty array if no new messages.                          |
| CLIENT_ACK  | Client → Home Relay | envelope_id, seq. Marks envelope as delivered. Idempotent.                               |
| PUSH        | Home Relay → Client | Unsolicited envelope delivery over WebSocket. Client responds with CLIENT_ACK.           |

**Relay ↔ Relay**

| **Message**   | **Direction**     | **Contents**                                                                               |
|-----------|-------------|------------|
| FORWARD       | Relay A → Relay B | Sealed Envelope (full wire bytes). Relay A expects MAILBOX_ACK or MAILBOX_NAK.             |
| MAILBOX_ACK   | Relay B → Relay A | envelope_id, mailbox_seq, epoch (directory fencing token). Confirms durable mailbox write. |
| MAILBOX_NAK   | Relay B → Relay A | envelope_id, reason (NOT_HOME, STORAGE_FULL, EPOCH_STALE). Relay A retains spool entry.    |
| SWIM_PING     | Relay → Relay     | Membership protocol probe. Contains sender’s membership view delta.                        |
| SWIM_PING_REQ | Relay → Relay     | Indirect probe request. Used when a direct SWIM_PING times out.                            |
| SWIM_ACK      | Relay → Relay     | Response to SWIM_PING or SWIM_PING_REQ. Contains responder’s membership view delta.        |

**Directory (Raft Group)**

| **Message** | **Direction**            | **Contents**                                                                                           |
|-----------|-------------|------------|
| DIR_LOOKUP  | Relay → Directory        | recipient_id. Returns (home_relay_id, epoch).                                                          |
| DIR_ASSIGN  | Relay → Directory Leader | user_id, relay_id. Assigns or reassigns a user’s home relay. Requires Raft commit.                     |
| DIR_WATCH   | Relay → Directory        | Subscribes to incremental changes. Relay receives a stream of (user_id, home_relay_id, epoch) updates. |

### 3.3 Message Lifecycle (Step by Step)

The following sequence traces a single message from sender to recipient. Each step is idempotent to support safe retransmission.

**Phase 1 — Encrypt and Submit**

1.  Client generates a fresh envelope_id (UUID v4) and increments the nonce counter for this conversation.

2.  Client computes chain_hash = HMAC-SHA256(prev_chain_hash || plaintext_body) and constructs the Plaintext Payload.

3.  Client encrypts the payload using ChaCha20Poly1305 with the shared session key and nonce. The MAC covers (version || envelope_id || sender_id || recipient_id || timestamp || ttl || nonce || ciphertext).

4.  Client sends SUBMIT to its connected relay. Adds (envelope_id, envelope, retry_count=0, next_retry_at=now+500ms) to pending_sends.

5.  Relay validates: envelope size ≤ 262,277 bytes, ttl > 0, version == 0x01. On failure, returns RELAY_NAK. On success, writes envelope to WAL, inserts envelope_id into dedup_bloom and dedup_exact, returns RELAY_ACK with relay_seq.

6.  Client receives RELAY_ACK, removes entry from pending_sends. If no RELAY_ACK within timeout, client retries (see 3.4).

**Phase 2 — Route**

1.  Relay A extracts recipient_id from the Envelope header (not encrypted) and looks up home_relay_id in directory_cache.

2.  If home_relay_id == self, skip to Phase 3.

3.  Relay A sends FORWARD to Relay B (the home relay). If Relay B is unreachable (connection refused, TCP timeout after 2s), Relay A inserts the envelope into outbound_spool with next_retry_at = now + 5s, attempt_count = 1.

4.  Relay B receives FORWARD. Checks dedup_bloom and dedup_exact. If duplicate, immediately returns MAILBOX_ACK (idempotent — the original delivery already succeeded).

5.  Relay B verifies it is the current home relay for recipient_id by checking that the request’s epoch matches its own directory epoch. If stale, returns MAILBOX_NAK(EPOCH_STALE).

**Phase 3 — Deliver to Mailbox**

1.  Relay B (home relay) appends the envelope to the recipient’s mailbox: assigns the next mailbox_seq, writes (seq, envelope_id, envelope_bytes, received_at) to durable storage.

2.  Relay B returns MAILBOX_ACK(envelope_id, mailbox_seq, epoch) to Relay A.

3.  Relay A receives MAILBOX_ACK, purges the spool entry (if any).

4.  If Relay A receives MAILBOX_NAK(NOT_HOME), it refreshes directory_cache via DIR_LOOKUP and re-routes. If NAK(EPOCH_STALE), it waits for the next directory refresh cycle.

**Phase 4 — Client Retrieval**

1.  If the recipient client has an active WebSocket, Relay B sends PUSH with the new envelope immediately.

2.  Otherwise, the client periodically sends FETCH(client_id, mailbox_cursor). Relay B returns all envelopes with seq > cursor, up to batch size 100.

3.  Client decrypts each envelope: verifies MAC, decrypts ciphertext, extracts plaintext payload, verifies chain_hash against local chain_hashes state. If chain_hash does not match, the client logs a chain_violation event and discards the message (potential replay or tampering).

4.  Client sends CLIENT_ACK(envelope_id, seq) for each successfully processed envelope. Relay B marks the entry as delivered.

5.  Client updates mailbox_cursor to the highest seq received.

**Phase 5 — End-to-End Acknowledgment**

1.  After successful decryption and chain hash verification, the recipient constructs an E2E ACK envelope: msg_type=0x03, body=original_envelope_id. This is encrypted and sent as a normal message back through the relay mesh to the sender.

2.  The sender receives the E2E ACK via its own mailbox, decrypts it, matches the original_envelope_id against pending_acks, and removes the entry. The UI may now show a “delivered” indicator.

3.  If the sender does not receive an E2E ACK within the ack_timeout (default: 5 minutes), and the recipient is believed to be online, the sender retransmits the original Envelope (same envelope_id). The relay mesh and recipient both deduplicate.

### 3.4 Timeouts and Retries

| **Timer**         | **Behavior**                                                                                                                                                                                                                                                                                       |
|---------|------------|
| ClientSubmitRetry | On SUBMIT, client starts a timer at 500ms. On expiry with no RELAY_ACK, retransmit identical Envelope. Exponential backoff: 500ms, 1s, 2s, 4s, ..., capped at 30s. Add uniform jitter ±25%. After 3 consecutive failures to the same relay, failover to the next relay in the client’s relay list. |
| SpoolDrainTimer   | Background goroutine/thread iterates outbound_spool every 1s. For each entry past its next_retry_at, attempt FORWARD. On failure: next_retry_at = now + min(5s × 2^attempt_count, 60s). On success: delete entry. Entries with age > envelope.ttl are expired and logged.                         |
| MailboxPollTimer  | If WebSocket is disconnected, client polls FETCH every 15 seconds. If WebSocket is connected, this timer is inactive (push delivery).                                                                                                                                                              |
| E2EAckTimer       | Sender starts a 5-minute timer per envelope. On expiry, check if recipient appears online (via presence hints). If yes, retransmit. If no, extend timer to 1 hour. After ttl expiry, remove from pending_acks and surface a “not delivered” status to the user.                                    |
| DirectoryRefresh  | Each relay refreshes directory_cache every 10 seconds via DIR_WATCH stream. On any MAILBOX_NAK(NOT_HOME) or MAILBOX_NAK(EPOCH_STALE), force an immediate DIR_LOOKUP for the affected user.                                                                                                         |
| SWIMProbeInterval | Every 500ms, each relay picks a random peer and sends SWIM_PING. If no SWIM_ACK within 200ms, send SWIM_PING_REQ to k=3 random other peers. If no indirect ACK within 500ms, mark peer as suspect. After 2s in suspect state with no recovery, mark as failed.                                     |
| BloomRotation     | The dedup_bloom filter is rotated every 12 hours. The relay maintains two generations: current and previous. Lookups check both. When a new generation starts, the oldest is discarded. This bounds the filter’s false positive rate as entries age out.                                           |
| MailboxTTLReaper  | Background task runs every 60 seconds. Scans mailboxes for entries where now - received_at > envelope.ttl. Expired entries are deleted and an envelope_expired log event is emitted.                                                                                                              |

### 3.5 Quorum Requirements

The relay layer deliberately avoids quorum-based consensus for message data. The only component requiring quorum is the directory Raft group:

- **Directory writes (DIR_ASSIGN):** Require a Raft majority (f+1 of 2f+1 directory replicas). This is the slow path, invoked only for user registration and home-relay reassignment, not on the message-send critical path.

- **Directory reads (DIR_LOOKUP):** Served from any replica or from the relay’s local cache. Stale reads cause mis-routes, which are detected by MAILBOX_NAK and self-correcting. No read quorum required.

- **Message writes:** Single-node write to the home relay’s WAL + mailbox. No quorum. This is the key design choice: availability over consistency for message data, with E2E ACKs closing the reliability loop.

> **Why No Consensus Per Message?**
>
> Running Raft or Paxos for every envelope would add 2–4 round-trip latencies per send and
> create a throughput bottleneck at the Raft leader. Since each mailbox has a single writer
> (the home relay), and clients deduplicate via envelope_id + chain hashes, the stronger
> consistency guarantee is unnecessary. The sender’s E2E ACK timeout detects the rare case
> where a home relay crashes after WAL write but before replication, triggering retransmission.

## 4. Replay Protection

Replay protection operates at three layers. An attacker must defeat all three to successfully replay a message.

### 4.1 Layer 1: Relay Bloom Filter + LRU Set

1.  On receiving any envelope (SUBMIT or FORWARD), the relay checks dedup_bloom for the envelope_id.

2.  If the Bloom filter returns negative, the envelope is definitely new. Proceed to WAL write.

3.  If the Bloom filter returns positive (possible duplicate), check dedup_exact (LRU hash set of last 1M IDs).

4.  If dedup_exact contains the ID, the envelope is a confirmed duplicate. Return RELAY_ACK (or MAILBOX_ACK) immediately without re-processing. Log envelope_duplicate event.

5.  If dedup_exact does not contain the ID, it is a Bloom false positive. Proceed as new. Insert ID into both dedup_bloom and dedup_exact.

**Bloom filter sizing:** For 10M entries and FPR = 0.001 (0.1%), we need approximately 14.4 bits per entry → 18 MiB. Using 10 hash functions (k = 10). Two generations × 18 MiB = 36 MiB total memory.

### 4.2 Layer 2: Client Chain Hash Verification

Even if an attacker replays an envelope that passes the relay’s Bloom filter (e.g., after filter rotation), the client detects it:

1.  The client maintains chain_hashes\[conversation_id\] = latest hash.

2.  On decryption, the client computes expected = HMAC-SHA256(chain_hashes\[conversation_id\] || plaintext_body).

3.  The client compares expected against the chain_hash field in the plaintext payload.

4.  If match: accept message, update chain_hashes\[conversation_id\] = chain_hash.

5.  If mismatch: discard message, log chain_violation event. This catches replays, reorderings, and message insertions.

> **Chain Hash as Conversation Integrity**
>
> The chain hash provides a tamper-evident, ordered log of each conversation. It is the
> cryptographic equivalent of a hash chain in a blockchain: any insertion, deletion, or
> reordering of messages breaks the chain and is detected. Unlike envelope_id dedup (which
> only catches exact replays), the chain hash catches all conversation-level integrity violations.

### 4.3 Layer 3: Timestamp Bounding

Relays apply a coarse time window as a first-pass filter:

- Reject envelopes with timestamp < now − 72 hours. This bounds the age of envelopes the relay will accept, reducing the useful window for replay attacks.

- Reject envelopes with timestamp > now + 5 minutes. This prevents pre-dated future envelopes.

- **This is a defense-in-depth measure only.** Correctness relies on Layers 1 and 2. Timestamp bounding catches trivially stale replays before they consume Bloom filter capacity.

## 5. Partition Tolerance

The system prioritizes availability during network partitions, accepting temporary message delay in exchange for uninterrupted send capability.

### 5.1 Behavior During Partition

1.  **Sender submits normally.** The sender’s local relay accepts the SUBMIT, writes to WAL, and returns RELAY_ACK. The sender sees “sent.” From the sender’s perspective, the message has been durably accepted.

2.  **Route fails, envelope is spooled.** When the local relay attempts FORWARD to the recipient’s home relay and fails, it inserts the envelope into outbound_spool. The SpoolDrainTimer retries with exponential backoff.

3.  **Recipients in the same partition are unaffected.** If both sender and recipient are homed on relays in the same partition, delivery proceeds normally. Only cross-partition messages are delayed.

4.  **Directory Raft may lose quorum.** If the partition splits the 5-node directory group so that no side has 3+ nodes, no new DIR_ASSIGN operations can commit. However, all relays continue using their cached directory_cache for routing. Existing user→relay mappings are unaffected.

5.  **New user registration is blocked.** Without directory quorum, new users cannot be assigned a home relay. This is an acceptable degradation: existing users continue to communicate.

### 5.2 Partition Healing

1.  When connectivity is restored, the SWIM protocol detects recovered peers within 2–3 probe intervals (~1–1.5 seconds).

2.  The SpoolDrainTimer immediately begins draining queued envelopes. Drain order is FIFO. Drain rate is throttled to 1,000 envelopes/second per destination relay to avoid overwhelming a recovering node.

3.  Destination relays deduplicate any envelopes that were delivered via an alternate path during the partition.

4.  The directory Raft group re-establishes quorum and processes any queued DIR_ASSIGN operations.

5.  Clients that received out-of-order messages (due to partition-delayed delivery) use the chain_hash and timestamp to reconstruct correct conversation ordering in the UI.

## 6. Safety Claims

The following invariants hold regardless of message loss, reordering, partition, or relay crashes:

**Invariant 1: No Plaintext Exposure**

Relay nodes never hold key material. Envelopes are encrypted with ChaCha20Poly1305 on the client before submission. A compromised relay yields ciphertext and metadata (sender_id, recipient_id, timestamps, sizes) but never plaintext. Breaking this invariant requires either compromising the client’s key or breaking the cipher.

**Invariant 2: No Undetected Replay**

A replayed envelope is detected by at least one of: (a) the relay Bloom filter + LRU set returning a duplicate hit, (b) the client’s chain hash verification failing, or (c) the client’s seen_ids set containing the envelope_id. For a replay to go undetected, all three mechanisms must fail simultaneously: the Bloom filter must have rotated, the LRU set must have evicted the ID, and the chain hash must match (which requires the replayed message to arrive in exactly the expected position in the conversation — impossible if any intervening message has been sent).

**Invariant 3: No Message Forgery**

The Poly1305 MAC covers the entire envelope. A forged or tampered envelope fails MAC verification on the recipient client and is discarded. Relays cannot forge envelopes because they do not possess the sender’s private key.

**Invariant 4: No Silent Message Loss**

A message is lost silently only if all of the following hold: (a) the home relay crashes after WAL write but before asynchronous replication, AND its disk is permanently destroyed, AND (b) the sender’s E2E ACK timer fires and the sender gives up retransmission (after ttl expiry). In practice, the sender is notified of non-delivery. The only silent path requires permanent disk loss, recipient offline > 30 days, and sender discard of pending_acks.

**Invariant 5: Exactly-Once Processing**

At-least-once delivery (via retransmission on timeout) combined with client-side deduplication (seen_ids set + chain hash) yields exactly-once processing at the application layer. The relay layer makes no exactly-once guarantee; it is the client’s responsibility to deduplicate.

**Invariant 6: Conversation Integrity**

The HMAC chain hash provides a tamper-evident, ordered log of each conversation. Reordering, insertion, or deletion of a message within a conversation is detected by the recipient because the chain hash will not match. This is verified on every message decryption.

## 7. Liveness Assumptions

Liveness (eventual delivery) depends on the following assumptions. Violation of any assumption causes graceful degradation, not safety violation.

| **ID** | **Assumption**                                                                                                     | **If Violated**                                                                                                                      |
|------|--------------|---------------|
| L1     | Partitions are finite: every network partition eventually heals.                                                   | Spooled envelopes for the isolated partition are never delivered. Sender’s E2E ACK timer fires; sender sees “not delivered.”         |
| L2     | At least one relay path exists between sender’s relay and recipient’s home relay during non-partitioned intervals. | Messages cannot be routed. Relay logs unreachable_destination. Requires operator intervention (add relay, fix network).              |
| L3     | Directory Raft group eventually achieves quorum after partition.                                                   | New user registrations blocked. Existing routing continues from cache. No progress on home-relay reassignment.                       |
| L4     | Recipient comes online within envelope TTL (default 30 days).                                                      | Envelope expires from mailbox. Sender’s pending_acks entry reaches TTL; sender sees “not delivered.”                                 |
| L5     | Home relay’s durable storage survives crash (disk intact).                                                         | Envelopes on failed disk are lost. Sender’s E2E ACK timer fires, triggering retransmission to the new home relay (after DIR_ASSIGN). |

> **Note on FLP**
>
> In a purely asynchronous system, guaranteed delivery is impossible (analogous to the
> FLP impossibility for consensus). Our liveness relies on the practical assumption that
> network delays are eventually bounded and partitions eventually heal (partial synchrony).

## 8. Observability Plan

Effective debugging of distributed messaging requires structured logging and metrics. This section defines exactly what to log and measure to diagnose both liveness failures (non-termination) and safety violations (conflicting decisions).

### 8.1 Structured Log Events

Each relay emits structured JSON log entries for the following events. Every log line includes envelope_id as the correlation key, enabling end-to-end tracing of a single message across the mesh.

| **Event**            | **Fields Logged**                                                     | **Diagnostic Purpose**                                  |
|---------|-----------------|----------------------|
| envelope_received    | envelope_id, sender_id, recipient_id, relay_id, size_bytes, timestamp | Entry point trace. Confirms the relay saw the envelope. |
| envelope_forwarded   | envelope_id, from_relay, to_relay, latency_ms                         | Hop-by-hop trace. Identifies slow links or black holes. |
| envelope_spooled     | envelope_id, relay_id, dest_relay_id, reason                          | Signals routing failure. High rate = partition.         |
| envelope_delivered   | envelope_id, relay_id, mailbox_seq, recipient_id                      | Confirms durable mailbox write.                         |
| envelope_acked       | envelope_id, client_id, ack_type (CLIENT|E2E), latency_ms            | Closes the delivery loop.                               |
| envelope_expired     | envelope_id, relay_id, age_hours                                      | Tracks TTL expiration.                                  |
| envelope_duplicate   | envelope_id, relay_id, dedup_layer (bloom|lru|exact)                | Confirms dedup is working.                              |
| spool_drained        | envelope_id, dest_relay_id, attempts, total_spool_time_ms             | Tracks partition recovery latency.                      |
| directory_refresh    | relay_id, entries_updated, stale_entries_evicted                      | Tracks directory cache freshness.                       |
| chain_violation      | envelope_id, client_id, expected_hash, received_hash                  | Safety-critical: potential replay or tampering.         |
| split_brain_detected | recipient_id, relay_a, relay_b, epoch_a, epoch_b                      | Two relays claim to be home for the same user.          |

### 8.2 Key Metrics

**Liveness Indicators**

- **delivery_latency_p99 (histogram):** Time from envelope_received to envelope_acked(CLIENT). Alert if > 5s for 5 minutes. Sustained elevation indicates congestion or partition.

- **spool_depth (gauge, per relay):** Number of entries in outbound_spool. Alert if > 10,000 for 2 minutes. Indicates destination relay is down or partitioned.

- **spool_age_max_seconds (gauge):** Age of the oldest spool entry. Alert if > 3,600 (1 hour). Indicates a long-lived partition. Escalate to on-call.

- **e2e_ack_pending_count (gauge, per sender relay):** Number of envelopes awaiting E2E ACK. Alert if > 500 for 10 minutes. Recipients may be unreachable.

- **spool_drain_rate (counter):** Envelopes drained per second after partition heals. Should spike to the throttle limit (1,000/s) and then drop to near zero.

**Safety Indicators**

- **chain_violation_total (counter):** Any non-zero value is a potential safety incident. Should trigger an immediate page. Investigate the envelope_id via the trace store.

- **split_brain_detected_total (counter):** Any non-zero value triggers investigation. Cross-reference with directory_raft_leader_changes to identify the cause.

- **bloom_false_positive_rate (gauge):** Measured by comparing Bloom positives against LRU negatives. Alert if > 0.01 (1%). Indicates filter saturation; increase capacity or rotate faster.

- **directory_raft_leader_changes (counter):** Alert if > 3 in 10 minutes. Indicates Raft instability or network issues between directory replicas.

### 8.3 Distributed Tracing

Every envelope carries an OpenTelemetry trace context (W3C traceparent header) injected by the sender client and propagated through each relay hop. Sampling policy:

- **Normal traffic:** 1% sampling. Enough for baseline latency analysis without storage overhead.

- **Spooled envelopes:** 100% sampling. These are the interesting failure cases and we need full visibility.

- **Chain violations:** 100% sampling with extended retention (90 days). These are potential safety incidents.

### 8.4 Debugging Playbook

**Symptom: Non-Termination (message submitted but never acknowledged)**

1.  Query the trace store by envelope_id. Identify the last relay that logged an event for this envelope.

2.  If the last event is envelope_spooled: the destination relay is unreachable. Check spool_depth on the source relay. Cross-reference with membership_view to confirm the destination’s status (alive, suspect, failed).

3.  If the last event is envelope_forwarded but no envelope_delivered follows: the FORWARD reached the destination relay but was not written to the mailbox. Check the destination relay’s logs for MAILBOX_NAK events. Common cause: EPOCH_STALE (stale directory assignment during reassignment).

4.  If envelope_delivered exists but no envelope_acked(CLIENT): the recipient client is offline or has a bug. Check the mailbox’s un-ACKed count and the client’s last connection timestamp in the connection_table.

5.  If envelope_acked(CLIENT) exists but no envelope_acked(E2E): the return path (recipient → sender) is broken. Trace the E2E ACK envelope as a separate message through the same pipeline.

**Symptom: Conflicting Decisions (two relays serve the same mailbox)**

1.  The split_brain_detected alert fires. Collect envelope_delivered logs from both relays for the affected recipient_id.

2.  Compare the epoch values. The relay with the higher epoch is authoritative (it has the more recent directory assignment).

3.  The stale relay (lower epoch) should have received a MAILBOX_NAK(EPOCH_STALE) from a routing peer but may have missed it due to caching. Force a directory refresh on the stale relay.

4.  Drain the stale relay’s mailbox for this user to the authoritative relay. Use an operator tool that reads the stale mailbox and re-submits each envelope as a FORWARD to the correct home relay.

5.  Root-cause the split brain: check directory_raft_leader_changes and the Raft log for the reassignment event. The most common cause is a leader failover during a DIR_ASSIGN that committed on the new leader but whose response was lost to the requesting relay.

**Symptom: Bloom Filter Saturation**

1.  The bloom_false_positive_rate metric exceeds 0.01. This means the filter is rejecting new envelopes as duplicates.

2.  Check the filter generation age. If the current generation is older than 12 hours, the rotation timer may have stalled. Restart the rotation.

3.  If both generations are within age, the traffic volume has exceeded the filter’s 10M capacity. Increase the filter size (doubling to 20M entries costs ~36 MiB additional memory) and redeploy.

## 9. Garbage Collection

Without garbage collection, the WAL, mailbox, and spool grow unbounded. The following mechanisms reclaim storage safely:

- **Mailbox GC:** After a CLIENT_ACK is received for a mailbox entry, the entry enters a grace period (default: 24 hours) to allow for late-arriving duplicate FORWARDs to match against the dedup filter. After the grace period, the entry is deleted.

- **WAL GC:** WAL entries are eligible for truncation once the envelope has been either (a) MAILBOX_ACKed by the destination and removed from the outbound_spool, or (b) expired by TTL. WAL truncation runs every 60 seconds and advances a low-water mark.

- **Spool GC:** Spool entries whose envelope TTL has expired are deleted by the SpoolDrainTimer. An envelope_expired event is logged.

- **Bloom filter GC:** Handled by the generation rotation mechanism (Section 3.4). No explicit GC needed.

> **Caveat: Replication Lag**
>
> If asynchronous log shipping to a secondary relay is enabled, the WAL low-water mark must
> not advance past the secondary’s replication cursor. Otherwise, a primary crash + failover
> would lose unreplicated envelopes. The WAL GC checks min(local_ack_watermark,
> replication_cursor) before truncating.

## 10. Future Work

- **Multi-device fan-out:** Replicate each envelope to all of a user’s registered devices, each with its own session key. Requires a per-user device registry and fan-out at the mailbox layer.

- **Forward secrecy:** Integrate Double Ratchet (Signal Protocol) or MLS at the session key layer to provide per-message forward secrecy and post-compromise security.

- **Byzantine relay tolerance:** Replace honest-but-curious assumption with BFT consensus for environments with untrusted relay operators.

- **Onion routing:** Route envelopes through multiple relay hops with layered encryption to reduce metadata leakage to any single relay.

- **Formal verification in TLA+:** Model the protocol state machine and mechanically verify Invariants 1–6 and Liveness Assumptions L1–L5.

*End of Document*
