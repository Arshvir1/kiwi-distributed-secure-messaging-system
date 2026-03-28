# Kiwi - Distributed Secure Messaging System

A relay-based store-and-forward messaging system built on the [dslabs](https://github.com/emichael/dslabs) distributed systems testing framework. Clients exchange encrypted messages through a mesh of relay nodes, with a directory service mapping users to their home relays.

## First Time Setup

### Prerequisites

- **JDK 21** (JDK 26 is not supported by Gradle 8.x)
- **Git**

### Build and Run Tests

```bash
# Clone the repository
git clone <repo-url> && cd kiwi

# Build the project (uses the included Gradle wrapper)
./gradlew compileJava

# Run the secure messaging tests (19 tests)
./gradlew labTest

# Run the framework self-tests
./gradlew test
```

### Notes

- The Gradle wrapper (`gradlew`) downloads Gradle 8.5 automatically on first run.
- Lombok annotation processing is configured for all source sets. No IDE plugin setup is needed for building from the command line, but installing the Lombok plugin in your IDE will give you autocomplete and error highlighting.
- `lombok.config` enables **fluent accessors**, so generated getters/setters use `field()` / `field(val)` instead of `getField()` / `setField(val)`.

## Architecture Overview

The system has three node types:

1. **MessagingClient** - Encrypts outbound messages into sealed envelopes, submits them to its connected relay, fetches/receives messages from its home relay's mailbox, decrypts and verifies chain hashes.
2. **RelayNode** - Acts as both a router and a mailbox server. Accepts envelopes from clients or peer relays, looks up the recipient's home relay in the directory, forwards or delivers locally. Manages per-user mailboxes and handles deduplication.
3. **DirectoryNode** - Maintains the authoritative user-to-home-relay mapping. In production this would be a Raft group; here it is a single node for testing simplicity.

Message flow: Client A seals an envelope -> submits to Relay X -> Relay X looks up recipient in Directory -> forwards to Relay Y (recipient's home relay) -> Relay Y stores in mailbox -> Client B fetches or receives push.

## Features

- **End-to-end encryption** using ChaCha20-Poly1305 (Bouncy Castle) with AAD binding envelope headers to ciphertext
- **Chain hashing** for message ordering verification per conversation
- **Two-layer deduplication** with Bloom filter (probabilistic, fast) + bounded LRU set (exact)
- **Store-and-forward relay mesh** with directory-based routing
- **Retry with exponential backoff** for message submission
- **Outbound spool** for envelopes that cannot be forwarded immediately
- **Mailbox TTL expiration** for automatic cleanup of old entries

## Test Summary

All 19 tests in `SecureMessagingTest` (run via `./gradlew labTest`):

| Test | Description |
|------|-------------|
| test01 | Client sends a message and receives relay ACK |
| test02 | Client 1 sends to Client 2, Client 2 fetches the message |
| test03 | Client sends three messages sequentially, all ACKed |
| test04 | Message routes across different relays via directory |
| test05 | Messages between clients on the same relay are delivered locally |
| test06 | Message is delivered despite unreliable network (retries) |
| test07 | Four clients send messages simultaneously |
| test08 | Chain hash produces correct linked HMAC chain |
| test09 | Bloom filter correctly identifies seen envelope IDs |
| test10 | LRU set evicts oldest entries and respects capacity |
| test11 | Seal/unseal round-trips correctly with valid key |
| test12 | PlaintextPayload serialize/deserialize round-trips |
| test13 | Shared secret derivation is symmetric and unique per pair |
| test14 | Two clients exchange messages in both directions |
| test15 | System works with three relay nodes |
| test16 | Five sequential sends succeed despite message drops |
| test17 | BFS search verifies send correctness under all orderings |
| test18 | BFS search verifies end-to-end delivery correctness |
| test19 | Relay deduplicates retransmitted envelope — mailbox receives exactly once |

## File Summary

### Lab Source (`lab/src/dslabs.securemessaging/`)

| File | Description |
|------|-------------|
| `MessagingClient.java` | Client node. Handles encryption, envelope construction, submission with retries, fetching, decryption, chain hash verification, and ACKs. |
| `RelayNode.java` | Relay node. Routes envelopes between clients and relays, manages per-user mailboxes, runs deduplication, spool draining, and TTL expiration. |
| `DirectoryNode.java` | Directory service node. Maps user addresses to their home relay. Handles lookup and assignment requests. |
| `MessagingApplication.java` | Defines the application-layer `Command` and `Result` types: `Send`, `Fetch`, `SendOk`, `FetchOk`, `ReceivedMessage`. |
| `Messages.java` | All protocol message types: client-relay (`SubmitMessage`, `RelayAckMessage`, `FetchMessage`, etc.), relay-relay (`ForwardMessage`, `MailboxAckMessage`), and relay-directory (`DirLookupRequest`, `DirAssignRequest`, etc.). |
| `Timers.java` | Timer types for retries and periodic tasks: `ClientSubmitRetryTimer`, `FetchRetryTimer`, `SpoolDrainTimer`, `MailboxTTLReaperTimer`, `BloomRotationTimer`, etc. |
| `Envelope.java` | Wire-format envelope that wraps every message transiting the relay mesh. Contains sender/recipient, sealed ciphertext, envelope ID, version, and TTL. |
| `PlaintextPayload.java` | Plaintext structure inside the envelope's ciphertext field. Contains message type, chain hash, and body. Supports serialize/deserialize. |
| `CryptoUtils.java` | Cryptographic utilities: SHA-256 hashing, HMAC-SHA256 chain hashing, shared secret derivation, and ChaCha20-Poly1305 authenticated encryption with AAD support. |
| `BloomFilter.java` | Probabilistic set membership filter for fast envelope deduplication. Uses deterministic hash functions. |
| `LRUSet.java` | Bounded least-recently-used set for exact deduplication. Evicts the oldest entry when capacity is exceeded. |
| `MailboxEntry.java` | A single entry in a user's mailbox on their home relay. Tracks sequence number, envelope, receive time, and delivery status. |
| `SpoolEntry.java` | An entry in the relay's outbound spool for envelopes awaiting retry. Tracks destination relay, attempt count, and next retry time. |

### Framework (`framework/`)

The dslabs framework provides the distributed systems testing infrastructure. Key interfaces used by the lab code:

| File | Description |
|------|-------------|
| `framework/src/.../Node.java` | Base class for all distributed nodes. Provides `send()`, `set()` (timers), and `address()`. Message handlers are `handleXxx()` methods; timer handlers are `onXxx()` methods (discovered via reflection). |
| `framework/src/.../Client.java` | Interface for client nodes. Requires `sendCommand()` and `hasResult()`/`getResult()`. Clients are closed-loop (one outstanding command at a time). |
| `framework/src/.../Application.java` | Interface for application state machines. Defines `execute(Command): Result`. |
| `framework/src/.../Address.java` | Node identity type used for message routing. |
| `framework/src/.../Message.java` | Marker interface for all protocol messages. |
| `framework/src/.../Timer.java` | Marker interface for all timer types. |
