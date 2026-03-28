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

### Encryption is Simulated

The design doc specifies XChaCha20-Poly1305 authenticated encryption.
`CryptoUtils.seal()` stores plaintext in the clear and computes an
HMAC-SHA256 MAC instead.

**Why:** DSLabs runs all nodes in the same JVM process. Real encryption
would provide no security boundary since all nodes share the same heap —
any node could read any other node's memory directly. The MAC still provides
real integrity verification: `unseal()` returns null on MAC failure, and the
client discards tampered envelopes. The cryptographic primitives (SHA-256,
HMAC-SHA256, shared secret derivation, chain hashing) are all real JDK
implementations.

**What this means for the security claims:** Invariant 1 (no plaintext
exposure) and Invariant 3 (no message forgery) hold at the protocol level
but are not enforced at the JVM level in the test harness.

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

## Known Limitations

- Multi-device fan-out is not implemented (Section 10)
- SWIM membership protocol is not implemented — relay mesh topology is
  static in tests
- Bloom filter rotation never fires in tests (interval too long)
- Directory has no fault tolerance
- Forward secrecy (Double Ratchet) is not implemented