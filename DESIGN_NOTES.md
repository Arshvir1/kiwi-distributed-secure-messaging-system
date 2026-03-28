# Design Notes

This document bridges the gap between the design doc and the implementation,
explains simplifications made for the DSLabs testing environment, and states
the primary system tradeoff explicitly.

## Primary Tradeoff: Availability over Consistency for Message Data

We deliberately sacrificed consistency and durability guarantees for message
data to preserve availability and low latency on the send critical path.

**What this means concretely:**
Message writes are single-node. The home relay writes to its WAL and mailbox
and immediately returns RELAY_ACK. There is no quorum, no replication
round-trip, and no consensus per message.

**What this costs:**
If a home relay crashes after writing to its WAL but before replicating to
a secondary, messages on that relay are permanently lost. The sender does not
know delivery failed until the E2E ACK timer fires (up to 5 minutes). Silent
message loss requires permanent disk destruction, but it is possible —
Invariant 4 in the design doc names this explicitly.

**Why this was the right call:**
Running Raft or Paxos per envelope would add 2–4 round-trip latencies per
send and create a throughput bottleneck at the Raft leader. Each mailbox has
exactly one writer (the home relay), so the stronger consistency guarantee
buys nothing in the common case. The E2E ACK protocol closes the reliability
loop for the rare failure case. This tradeoff shapes the entire system design:
it is why E2E ACKs exist, why the outbound spool exists, and why chain hashes
are needed for conversation integrity.

## Implementation Simplifications

### Encryption: From Simulated to Real

> **Note:** The original implementation simulated encryption by storing
> plaintext with an HMAC-SHA256 MAC. This was later replaced with real
> ChaCha20-Poly1305 authenticated encryption. The section below documents
> the current implementation.

### Encryption Implementation

The system implements **ChaCha20-Poly1305** authenticated encryption (AEAD) to ensure both confidentiality and integrity of message payloads.

**Implementation Details:**
- **Primitive:** We use the standard RFC 7539 implementation of ChaCha20-Poly1305 provided by the Bouncy Castle library.
- **Authenticated Data (AAD):** To prevent metadata tampering or "envelope swapping," we bind the envelope headers (Version, EnvelopeID, Sender, Recipient, Timestamp, and TTL) to the ciphertext. Any modification to these fields by a relay or malicious actor will cause `unseal()` to fail during MAC verification.
- **Nonce Selection:** We currently utilize a **12-byte (96-bit) random nonce** for each encryption operation.

**Why the 12-byte random nonce is sufficient for now:**
While the design doc initially suggested XChaCha20 (24-byte nonces) for stateless random generation, the 12-byte implementation is robust for our current requirements:
1. **Collision Probability:** In the DSLabs testing environment, we send fewer than $10^6$ messages. With a 96-bit space, the mathematical probability of a random nonce collision (the "Birthday Paradox" risk) is effectively zero within the scope of our test suite.
2. **Library Compatibility:** The standard 12-byte nonce is the most widely supported "out-of-the-box" AEAD primitive in Java security providers, ensuring better compatibility with standard framework tools.
3. **Transition Path:** The system architecture is designed such that switching to a 24-byte nonce (XChaCha20) or a deterministic counter-based nonce would only require a localized change in `CryptoUtils`, without altering the `MessagingClient` logic.

### Implementation Simplifications

#### Encryption is Functional but "In-Process"
The encryption primitives (ChaCha20, Poly1305, SHA-256) are real, functional implementations. However, because DSLabs runs all nodes in the same JVM process, this provides a **logical** security boundary rather than a **physical** one.
- **Logical Enforcement:** Invariants regarding message privacy (no plaintext exposure) and integrity (no forgery) are verified by the fact that `RelayNodes` cannot "peek" into the `SealedData` without the shared secret, and clients will drop any envelope that fails the MAC check.
- Since all nodes share the same heap, a compromised node could technically read any other node's memory.

### What this means for the security claims:

* **Invariant 1 (Confidentiality):** Relay nodes and the Directory service have no access to message plaintext. Because we use a real AEAD cipher, even if a relay captures an envelope, the payload is cryptographically indistinguishable from random noise without the 256-bit shared secret derived from the user's private keys.
* **Invariant 2 (Metadata Integrity):** The use of **Authenticated Data (AAD)** binds the envelope headers (Sender, Recipient, Timestamp) to the ciphertext. This prevents "Enveloping Attacks" where a malicious relay might attempt to swap a legitimate ciphertext into an envelope with a different Recipient ID or a future Timestamp.
* **Invariant 3 (No Message Forgery):** Because the Poly1305 MAC is calculated using the shared secret, no third party (including the relay) can forge a message that a client will accept. `unseal()` will return `null` and the client will silently drop the forged message.
* **Residual Risk (Nonce Reuse):** The security of the 12-byte random nonce relies on the statistical rarity of collisions. While sufficient for the testing volume, a production-scale implementation would move to a 24-byte XChaCha20 nonce or a stateful counter to eliminate the theoretical "Birthday Paradox" risk of (Key, Nonce) reuse.

### DirectoryNode is a Single Node

The design doc describes the directory as a 2f+1 Raft group. The
implementation uses a single `DirectoryNode` with no replication.

**Why:** Implementing Raft within DSLabs for the directory would have
consumed the majority of the project time without adding to the core
messaging protocol work. The single-node directory lets us focus depth
on the relay mesh, deduplication, and E2E delivery guarantees.

**What this costs:** A crashed `DirectoryNode` permanently loses all
user→relay mappings with no recovery path. This is a real single point
of failure. In production this would be the first thing to fix.

### Timers Scheduled but Not All Active in Tests

`BloomRotationTimer` and `DirectoryRefreshTimer` are defined and scheduled
in `RelayNode.init()`. In the DSLabs test harness, timers fire based on
the framework's simulated clock. The rotation interval (12 hours) and
refresh interval (10 seconds) are too long to exercise within normal test
runs. The dedup correctness is verified via the LRU set, which is always
active.

### Spool TTL Uses Logical Clock

The spool TTL expiry check uses `tsCounter` (a logical clock) rather than
wall-clock seconds. The envelope TTL is specified in seconds (30 days =
2,592,000). In the test harness this approximation is safe since no test
runs long enough for entries to expire. In production this would use real
millisecond timestamps.

## What the BFS Tests Verify

test17 and test18 use the DSLabs model checker (BFS over all possible
message orderings) to verify:

- `RESULTS_OK`: no client ever receives an incorrect result under any
  message ordering
- `CLIENTS_DONE`: there exists at least one execution path where all
  clients complete successfully (liveness)

Both tests complete in under 0.5 seconds, meaning the reachable state
space is small and fully explored. This is a strength (complete verification
for the tested topology) and a known limitation (two relays, one message —
not production scale). The BFS does not verify all invariants from the
design doc; chain hash rejection and deduplication are verified by
test08–test10 and test19 respectively.

## Known Protocol Gaps (Deferred to Design Reflection)

These are known divergences between the protocol specification and the
current implementation. They are documented here rather than fixed because
(a) fixing them risks destabilizing the test suite close to the deadline,
and (b) they are good material for the design reflection.

### RelayNAK Treated as Success

`handleRelayNakMessage` in `MessagingClient` completes the Send command
with `SendOk` regardless of the rejection reason. Invalid, expired, or
rate-limited envelopes are indistinguishable from successful sends at the
application layer. The protocol intends these to be observable errors.

### Forward Epoch Validation Missing

`handleForwardMessage` in `RelayNode` accepts and delivers any forwarded
envelope without checking whether the epoch is stale or whether this relay
is actually the current home relay. The protocol specifies that the relay
should return `MAILBOX_NAK(EPOCH_STALE)` or `MAILBOX_NAK(NOT_HOME)` in
these cases. Without this check, a stale directory cache can cause
duplicate mailbox writes during home relay reassignment.

### E2EAckTimer Not Scheduled

The `E2EAckTimer` handler exists in `MessagingClient` but the timer is
never scheduled in the send path. The design doc (Section 3.4) specifies
a per-envelope 5-minute timeout after which the sender retransmits if no
E2E ACK has been received. Currently the sender never retransmits based
on E2E ACK timeout — it only retransmits on RELAY_ACK timeout.

### Mailbox Reaper Deletes Delivered Entries, Not TTL-Expired Entries

`onMailboxTTLReaperTimer` removes entries where `delivered == true` rather
than entries where `now - receivedAt > envelope.ttl()`. The design doc
(Section 9) specifies TTL-based expiry. The current behavior is closer to
a delivered-entry cleanup than a true TTL reaper.

### Retry Cap Tuned for Test Stability

`MAX_RETRY_MILLIS` is set to 5s rather than the 30s specified in the
design doc. Under 50% message loss in the DSLabs test harness, the 30s
cap caused intermittent timeouts in test16. The 5s cap is a lab-specific
tuning decision — production would use the full 30s cap with jitter and
relay failover as specified.

## Known Limitations

- Multi-device fan-out is not implemented (Section 10)
- SWIM membership protocol is not implemented — relay mesh topology is
  static in tests
- Bloom filter rotation never fires in tests (interval too long)
- Directory has no fault tolerance
- Forward secrecy (Double Ratchet) is not implemented