package dslabs.securemessaging;

import dslabs.framework.Address;
import dslabs.framework.Command;
import dslabs.framework.Result;
import dslabs.framework.testing.LocalAddress;
import dslabs.framework.testing.StateGenerator;
import dslabs.framework.testing.StateGenerator.StateGeneratorBuilder;
import dslabs.framework.testing.Workload;
import dslabs.framework.testing.junit.BaseJUnitTest;
import dslabs.framework.testing.junit.Lab;
import dslabs.framework.testing.junit.Part;
import dslabs.framework.testing.junit.RunTests;
import dslabs.framework.testing.junit.SearchTests;
import dslabs.framework.testing.junit.TestDescription;
import dslabs.framework.testing.junit.TestPointValue;
import dslabs.framework.testing.junit.UnreliableTests;
import dslabs.framework.testing.runner.RunState;
import dslabs.framework.testing.search.SearchState;
import dslabs.framework.testing.utils.SerializableFunction;
import dslabs.securemessaging.MessagingApplication.Fetch;
import dslabs.securemessaging.MessagingApplication.FetchOk;
import dslabs.securemessaging.MessagingApplication.ReceivedMessage;
import dslabs.securemessaging.MessagingApplication.Send;
import dslabs.securemessaging.MessagingApplication.SendOk;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import lombok.NonNull;
import org.apache.commons.lang3.tuple.ImmutablePair;
import org.apache.commons.lang3.tuple.Pair;
import org.junit.Test;
import org.junit.experimental.categories.Category;

import static dslabs.framework.testing.StatePredicate.CLIENTS_DONE;
import static dslabs.framework.testing.StatePredicate.RESULTS_OK;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Comprehensive test suite for the Distributed Secure Messaging system.
 *
 * Tests cover:
 *   - Basic send/receive across relays
 *   - Local (same-relay) delivery
 *   - Multi-message conversations
 *   - Cross-relay routing via directory service
 *   - Client retry with exponential backoff
 *   - Deduplication (Bloom filter + LRU set)
 *   - Chain hash integrity verification
 *   - Envelope seal/unseal (simulated encryption + HMAC)
 *   - Unreliable network tolerance
 *   - Multiple simultaneous clients
 *   - Bidirectional messaging
 *   - Three-relay topology
 *   - Payload serialization round-trip
 *   - BFS search correctness under all message orderings
 */
@Lab("2")
public final class SecureMessagingTest extends BaseJUnitTest {

    /* --- Addresses ------------------------------------------------------- */
    static final Address directoryAddr = new LocalAddress("directory");
    static final Address relay1Addr    = new LocalAddress("relay1");
    static final Address relay2Addr    = new LocalAddress("relay2");
    static final Address relay3Addr    = new LocalAddress("relay3");

    /* --- Default user→relay assignments --------------------------------- */
    static Map<Address, Address> defaultAssignments() {
        Map<Address, Address> m = new HashMap<>();
        m.put(client(1), relay1Addr);   // client1 → relay1
        m.put(client(2), relay2Addr);   // client2 → relay2
        m.put(client(3), relay1Addr);   // client3 → relay1 (same as client1)
        m.put(client(4), relay2Addr);   // client4 → relay2
        return m;
    }

    static Address homeRelayFor(Address clientAddr) {
        return defaultAssignments().getOrDefault(clientAddr, relay1Addr);
    }

    /* --- Parser for repeated-send workloads ----------------------------- */
    private static final class SendParser implements
            SerializableFunction<Pair<String, String>, Pair<Command, Result>> {
        @Override
        public Pair<Command, Result> apply(
                @NonNull Pair<String, String> p) {
            // commandString format: "recipientId:body"
            String[] parts = p.getLeft().split(":", 2);
            return new ImmutablePair<>(
                    new Send(new LocalAddress(parts[0]), parts[1]),
                    new SendOk());
        }
    }

    static Workload repeatedSends(String recipientId, int n) {
        return Workload.builder().parser(new SendParser())
                       .commandStrings(recipientId + ":msg-%i")
                       .resultStrings("ignored")
                       .numTimes(n).build();
    }

    /* --- StateGenerator builder ----------------------------------------- */
    static StateGeneratorBuilder builder() {
        Map<Address, Address> assignments = defaultAssignments();
        Address[] allRelays = { relay1Addr, relay2Addr };

        StateGeneratorBuilder b = StateGenerator.builder();
        b.serverSupplier(a -> {
            if (a.equals(directoryAddr)) {
                return new DirectoryNode(a, assignments);
            } else {
                return new RelayNode(a, directoryAddr, allRelays);
            }
        });
        b.clientSupplier(a -> new MessagingClient(a, homeRelayFor(a)));
        b.workloadSupplier(Workload.emptyWorkload());
        return b;
    }

    /* --- Setup ----------------------------------------------------------- */

    @Override
    protected void setupRunTest() {
        runState = new RunState(builder().build());
        runState.addServer(directoryAddr);
        runState.addServer(relay1Addr);
        runState.addServer(relay2Addr);
    }

    @Override
    protected void setupSearchTest() {
        initSearchState = new SearchState(builder().build());
        initSearchState.addServer(directoryAddr);
        initSearchState.addServer(relay1Addr);
        initSearchState.addServer(relay2Addr);
    }

    /* ====================================================================
       1. Basic Send — client gets relay ACK
       ==================================================================== */
    @Test(timeout = 10_000)
    @TestDescription("Client sends a message and receives relay ACK")
    @Category(RunTests.class)
    @TestPointValue(10)
    public void test01BasicSend() throws InterruptedException {
        Workload w = Workload.builder()
                .commands(new Send(client(2), "hello"))
                .results(new SendOk()).build();
        runState.addClientWorker(client(1), w);

        runSettings.addInvariant(RESULTS_OK);
        runState.run(runSettings);
    }

    /* ====================================================================
       2. Send + Receive — end-to-end delivery
       ==================================================================== */
    @Test(timeout = 15_000)
    @TestDescription("Client 1 sends to Client 2, Client 2 fetches the message")
    @Category(RunTests.class)
    @TestPointValue(15)
    public void test02BasicSendReceive() throws InterruptedException {
        runState.addClientWorker(client(1), Workload.builder()
                .commands(new Send(client(2), "hello world"))
                .results(new SendOk()).build());
        runState.addClientWorker(client(2), Workload.builder()
                .commands(new Fetch())
                .results(new FetchOk(Collections.singletonList(
                        new ReceivedMessage(client(1), "hello world"))))
                .build());

        runSettings.addInvariant(RESULTS_OK);
        runState.run(runSettings);
    }

    /* ====================================================================
       3. Multiple sequential sends
       ==================================================================== */
    @Test(timeout = 20_000)
    @TestDescription("Client sends three messages sequentially, all ACKed")
    @Category(RunTests.class)
    @TestPointValue(15)
    public void test03MultipleMessages() throws InterruptedException {
        runState.addClientWorker(client(1), Workload.builder()
                .commands(new Send(client(2), "msg1"),
                          new Send(client(2), "msg2"),
                          new Send(client(2), "msg3"))
                .results(new SendOk(), new SendOk(), new SendOk())
                .build());

        runSettings.addInvariant(RESULTS_OK);
        runState.run(runSettings);
    }

    /* ====================================================================
       4. Cross-relay routing (client1@relay1 → client2@relay2)
       ==================================================================== */
    @Test(timeout = 15_000)
    @TestDescription("Message routes across different relays via directory")
    @Category(RunTests.class)
    @TestPointValue(15)
    public void test04CrossRelayRouting() throws InterruptedException {
        runState.addClientWorker(client(1), Workload.builder()
                .commands(new Send(client(2), "cross-relay"))
                .results(new SendOk()).build());
        runState.addClientWorker(client(2), Workload.builder()
                .commands(new Fetch())
                .results(new FetchOk(Collections.singletonList(
                        new ReceivedMessage(client(1), "cross-relay"))))
                .build());

        runSettings.addInvariant(RESULTS_OK);
        runState.run(runSettings);
    }

    /* ====================================================================
       5. Same-relay local delivery (client1 & client3 both on relay1)
       ==================================================================== */
    @Test(timeout = 15_000)
    @TestDescription("Messages between clients on the same relay are delivered locally")
    @Category(RunTests.class)
    @TestPointValue(10)
    public void test05SameRelayDelivery() throws InterruptedException {
        runState.addClientWorker(client(1), Workload.builder()
                .commands(new Send(client(3), "local"))
                .results(new SendOk()).build());
        runState.addClientWorker(client(3), Workload.builder()
                .commands(new Fetch())
                .results(new FetchOk(Collections.singletonList(
                        new ReceivedMessage(client(1), "local"))))
                .build());

        runSettings.addInvariant(RESULTS_OK);
        runState.run(runSettings);
    }

    /* ====================================================================
       6. Unreliable network — sends still succeed via retransmission
       ==================================================================== */
    @Test(timeout = 30_000)
    @TestDescription("Message is delivered despite unreliable network (retries)")
    @Category({RunTests.class, UnreliableTests.class})
    @TestPointValue(15)
    public void test06UnreliableNetwork() throws InterruptedException {
        runState.addClientWorker(client(1), Workload.builder()
                .commands(new Send(client(2), "unreliable"))
                .results(new SendOk()).build());

        runSettings.networkUnreliable(true);
        runSettings.addInvariant(RESULTS_OK);
        runState.run(runSettings);
    }

    /* ====================================================================
       7. Multiple clients sending simultaneously
       ==================================================================== */
    @Test(timeout = 20_000)
    @TestDescription("Four clients send messages simultaneously")
    @Category(RunTests.class)
    @TestPointValue(10)
    public void test07MultipleClients() throws InterruptedException {
        runState.addClientWorker(client(1), Workload.builder()
                .commands(new Send(client(2), "from-1"))
                .results(new SendOk()).build());
        runState.addClientWorker(client(2), Workload.builder()
                .commands(new Send(client(1), "from-2"))
                .results(new SendOk()).build());
        runState.addClientWorker(client(3), Workload.builder()
                .commands(new Send(client(4), "from-3"))
                .results(new SendOk()).build());
        runState.addClientWorker(client(4), Workload.builder()
                .commands(new Send(client(3), "from-4"))
                .results(new SendOk()).build());

        runSettings.addInvariant(RESULTS_OK);
        runState.run(runSettings);
    }

    /* ====================================================================
       8. Chain hash integrity — unit test
       ==================================================================== */
    @Test(timeout = 5_000)
    @TestDescription("Chain hash produces correct linked HMAC chain")
    @TestPointValue(10)
    public void test08ChainHashIntegrity() {
        String secret = CryptoUtils.deriveSharedSecret("alice", "bob");
        String init   = CryptoUtils.initChainHash(secret);

        String h1 = CryptoUtils.nextChainHash(init, "hello");
        assertNotNull(h1);
        assertNotEquals(init, h1);

        // Second message chains from h1
        String h2 = CryptoUtils.nextChainHash(h1, "world");
        assertNotNull(h2);
        assertNotEquals(h1, h2);

        // Replaying "hello" from h1 position gives a different hash than h1
        String replay = CryptoUtils.nextChainHash(h1, "hello");
        assertNotEquals(h1, replay);

        // Deterministic: same inputs → same output
        assertEquals(h1, CryptoUtils.nextChainHash(init, "hello"));

        // Shared secret is symmetric
        assertEquals(secret,
                CryptoUtils.deriveSharedSecret("bob", "alice"));
    }

    /* ====================================================================
       9. Bloom filter dedup — unit test
       ==================================================================== */
    @Test(timeout = 5_000)
    @TestDescription("Bloom filter correctly identifies seen envelope IDs")
    @TestPointValue(10)
    public void test09BloomFilterDedup() {
        BloomFilter bloom = new BloomFilter(10_000, 7);

        assertFalse(bloom.mightContain("env-001"));
        bloom.add("env-001");
        assertTrue(bloom.mightContain("env-001"));

        bloom.add("env-002");
        assertTrue(bloom.mightContain("env-001"));
        assertTrue(bloom.mightContain("env-002"));

        // Bulk insert + verify
        for (int i = 0; i < 1000; i++) {
            bloom.add("batch-" + i);
        }
        for (int i = 0; i < 1000; i++) {
            assertTrue(bloom.mightContain("batch-" + i));
        }
    }

    /* ====================================================================
       10. LRU set bounded eviction — unit test
       ==================================================================== */
    @Test(timeout = 5_000)
    @TestDescription("LRU set evicts oldest entries when at capacity")
    @TestPointValue(10)
    public void test10LRUSetBounded() {
        LRUSet<String> lru = new LRUSet<>(5);

        lru.add("a"); lru.add("b"); lru.add("c");
        lru.add("d"); lru.add("e");
        assertTrue(lru.contains("a"));
        assertTrue(lru.contains("e"));

        // Adding a 6th element evicts "a" (least-recently used)
        lru.add("f");
        assertEquals(5, lru.size());
        assertFalse(lru.contains("a"));
        assertTrue(lru.contains("f"));
        assertTrue(lru.contains("b"));
    }

    /* ====================================================================
       11. Seal / Unseal (simulated authenticated encryption) — unit test
       ==================================================================== */
    @Test(timeout = 5_000)
    @TestDescription("XChaCha20-Poly1305 round-trips with correct key/AAD; fails on wrong key or tampered AAD")
    @TestPointValue(10)
    public void test11SealUnseal() {
        // Shared secret must be 32 bytes hex for our CryptoUtils.hexToBytes
        String key = CryptoUtils.sha256("my-secret-password"); 
        String message = "secret message";
        byte[] aad = CryptoUtils.buildAAD(1, "env-123", "senderA", "recipientB", 1614556800L, 60);

        // 1. Successful round-trip
        CryptoUtils.SealedData sealed = CryptoUtils.seal(message, key, aad);
        assertNotNull(sealed);
        assertEquals(message, CryptoUtils.unseal(sealed, key, aad));

        // 2. Failure: Wrong Key
        String wrongKey = CryptoUtils.sha256("wrong-password");
        String wrongKeyResult = CryptoUtils.unseal(sealed, wrongKey, aad);
        assertNull("Should fail with incorrect key", wrongKeyResult);

        // 3. Failure: Tampered AAD (Metadata Integrity)
        byte[] tamperedAad = "v1|env-123|senderA|HACKER_ID".getBytes(StandardCharsets.UTF_8);
        String tamperedAadResult = CryptoUtils.unseal(sealed, key, tamperedAad);
        assertNull("Should fail if associated data is tampered with", tamperedAadResult);
        
        // 4. Failure: Wrong Nonce (Simulated by creating a new sealed object with same data)
        CryptoUtils.SealedData tamperedNonce = new CryptoUtils.SealedData(sealed.ciphertext(), 
                CryptoUtils.bytesToHex(new byte[12])); // All zeros nonce
        String tamperedNonceResult = CryptoUtils.unseal(tamperedNonce, key, aad);
        assertNull("Should fail if nonce is modified", tamperedNonceResult);
    }

    /* ====================================================================
       12. PlaintextPayload serialization round-trip — unit test
       ==================================================================== */
    @Test(timeout = 5_000)
    @TestDescription("PlaintextPayload serialize/deserialize round-trips")
    @TestPointValue(5)
    public void test12PayloadSerialization() {
        PlaintextPayload txt = new PlaintextPayload(
                PlaintextPayload.MSG_TEXT, "abc123", "hello|world");
        assertEquals(txt, PlaintextPayload.deserialize(txt.serialize()));

        PlaintextPayload ack = new PlaintextPayload(
                PlaintextPayload.MSG_E2E_ACK, "", "env-id-42");
        assertEquals(ack, PlaintextPayload.deserialize(ack.serialize()));
    }

    /* ====================================================================
       13. Shared secret symmetry — unit test
       ==================================================================== */
    @Test(timeout = 5_000)
    @TestDescription("Shared secret derivation is symmetric and unique per pair")
    @TestPointValue(5)
    public void test13SharedSecretSymmetry() {
        String s1 = CryptoUtils.deriveSharedSecret("alice", "bob");
        String s2 = CryptoUtils.deriveSharedSecret("bob", "alice");
        assertEquals(s1, s2);

        String s3 = CryptoUtils.deriveSharedSecret("alice", "charlie");
        assertNotEquals(s1, s3);
    }

    /* ====================================================================
       14. Bidirectional messaging
       ==================================================================== */
    @Test(timeout = 20_000)
    @TestDescription("Two clients exchange messages in both directions")
    @Category(RunTests.class)
    @TestPointValue(10)
    public void test14BidirectionalComm() throws InterruptedException {
        runState.addClientWorker(client(1), Workload.builder()
                .commands(new Send(client(2), "ping"))
                .results(new SendOk()).build());
        runState.addClientWorker(client(2), Workload.builder()
                .commands(new Send(client(1), "pong"))
                .results(new SendOk()).build());

        runSettings.addInvariant(RESULTS_OK);
        runState.run(runSettings);
    }

    /* ====================================================================
       15. Three-relay topology
       ==================================================================== */
    @Test(timeout = 15_000)
    @TestDescription("System works with three relay nodes")
    @Category(RunTests.class)
    @TestPointValue(10)
    public void test15ThreeRelays() throws InterruptedException {
        Map<Address, Address> assignments = new HashMap<>();
        assignments.put(client(1), relay1Addr);
        assignments.put(client(2), relay3Addr);
        Address[] allRelays = { relay1Addr, relay2Addr, relay3Addr };

        StateGeneratorBuilder b = StateGenerator.builder();
        b.serverSupplier(a -> {
            if (a.equals(directoryAddr)) {
                return new DirectoryNode(a, assignments);
            } else {
                return new RelayNode(a, directoryAddr, allRelays);
            }
        });
        b.clientSupplier(a -> {
            Address home = assignments.getOrDefault(a, relay1Addr);
            return new MessagingClient(a, home);
        });
        b.workloadSupplier(Workload.emptyWorkload());

        runState = new RunState(b.build());
        runState.addServer(directoryAddr);
        runState.addServer(relay1Addr);
        runState.addServer(relay2Addr);
        runState.addServer(relay3Addr);

        runState.addClientWorker(client(1), Workload.builder()
                .commands(new Send(client(2), "three-relay"))
                .results(new SendOk()).build());

        runSettings.addInvariant(RESULTS_OK);
        runState.run(runSettings);
    }

    /* ====================================================================
       16. Repeated sends under unreliable network
       ==================================================================== */
    @Test(timeout = 60_000)
    @TestDescription("Five sequential sends succeed despite message drops")
    @Category({RunTests.class, UnreliableTests.class})
    @TestPointValue(15)
    public void test16RepeatedSendsUnreliable() throws InterruptedException {
        runState.addClientWorker(client(1), repeatedSends("client2", 5));

        runSettings.networkUnreliable(true);
        runSettings.addInvariant(RESULTS_OK);
        runState.run(runSettings);
    }

    /* ====================================================================
       17. Search test — basic send correctness under all orderings
       ==================================================================== */
    @Test
    @TestDescription("BFS search verifies send correctness under all orderings")
    @Category(SearchTests.class)
    @TestPointValue(20)
    public void test17SearchBasicSend() throws InterruptedException {
        initSearchState.addClientWorker(client(1), Workload.builder()
                .commands(new Send(client(2), "search-test"))
                .results(new SendOk()).build());

        searchSettings.addInvariant(RESULTS_OK)
                      .addGoal(CLIENTS_DONE)
                      .maxTimeSecs(30);
        bfs(initSearchState);
        assertGoalFound();
    }

    /* ====================================================================
       18. Search test — send + receive
       ==================================================================== */
    @Test
    @TestDescription("BFS search verifies end-to-end delivery correctness")
    @Category(SearchTests.class)
    @TestPointValue(20)
    public void test18SearchSendReceive() throws InterruptedException {
        initSearchState.addClientWorker(client(1), Workload.builder()
                .commands(new Send(client(2), "e2e-search"))
                .results(new SendOk()).build());
        initSearchState.addClientWorker(client(2), Workload.builder()
                .commands(new Fetch())
                .results(new FetchOk(Collections.singletonList(
                        new ReceivedMessage(client(1), "e2e-search"))))
                .build());

        searchSettings.addInvariant(RESULTS_OK)
                      .addGoal(CLIENTS_DONE)
                      .maxTimeSecs(60);
        bfs(initSearchState);
        assertGoalFound();
    }

    /* ====================================================================
    19. Exactly-once delivery under retransmission (dedup integration)
    ==================================================================== */
    @Test(timeout = 10_000)
    @TestDescription("Relay deduplicates retransmitted envelope — mailbox receives exactly once")
    @TestPointValue(15)
    public void test19DeduplicationExactlyOnce() {
        // This verifies end-to-end dedup when the same envelope_id is
        // submitted twice (simulating retransmission after a lost RELAY_ACK).
        Map<Address, Address> assignments = defaultAssignments();
        Address[] allRelays = {relay1Addr, relay2Addr};

        List<dslabs.framework.testing.MessageEnvelope> relay1Sent =
                new ArrayList<>();
        List<dslabs.framework.testing.MessageEnvelope> relay2Sent =
                new ArrayList<>();
        List<dslabs.framework.testing.MessageEnvelope> directorySent =
                new ArrayList<>();

        RelayNode relay1 = new RelayNode(relay1Addr, directoryAddr, allRelays);
        relay1.config(
                me -> relay1Sent.add(new dslabs.framework.testing.MessageEnvelope(
                        me.getLeft(), me.getMiddle(),
                        dslabs.framework.testing.utils.Cloning.clone(me.getRight()))),
                null,
                te -> {},
                e -> { throw new RuntimeException(e); },
                false);
        relay1.init();

        RelayNode relay2 = new RelayNode(relay2Addr, directoryAddr, allRelays);
        relay2.config(
                me -> relay2Sent.add(new dslabs.framework.testing.MessageEnvelope(
                        me.getLeft(), me.getMiddle(),
                        dslabs.framework.testing.utils.Cloning.clone(me.getRight()))),
                null,
                te -> {},
                e -> { throw new RuntimeException(e); },
                false);
        relay2.init();

        DirectoryNode directory = new DirectoryNode(directoryAddr, assignments);
        directory.config(
                me -> directorySent.add(new dslabs.framework.testing.MessageEnvelope(
                        me.getLeft(), me.getMiddle(),
                        dslabs.framework.testing.utils.Cloning.clone(me.getRight()))),
                null,
                te -> {},
                e -> { throw new RuntimeException(e); },
                false);
        directory.init();

        String senderId = client(1).toString();
        String receiverId = client(2).toString();
        String secret = CryptoUtils.deriveSharedSecret(senderId, receiverId);
        String chainHash = CryptoUtils.nextChainHash(
                CryptoUtils.initChainHash(secret), "dedup-body");
        PlaintextPayload payload = new PlaintextPayload(
                PlaintextPayload.MSG_TEXT, chainHash, "dedup-body");

        String envelopeId = "dedup-env-001";
        byte[] aad = CryptoUtils.buildAAD(Envelope.VERSION, envelopeId, senderId, receiverId, 0L, Envelope.DEFAULT_TTL);
        CryptoUtils.SealedData sealed =
                CryptoUtils.seal(payload.serialize(), secret, aad);

        Envelope envelope = new Envelope(
                Envelope.VERSION, envelopeId,
                client(1), client(2),
                0L, Envelope.DEFAULT_TTL, sealed.nonce(),
                sealed, CryptoUtils.hmacSha256(secret, envelopeId));
        SubmitMessage submit = new SubmitMessage(envelope);

        // First SUBMIT: relay1 ACKs, resolves directory, forwards to relay2,
        // relay2 delivers to mailbox and ACKs relay1.
        relay1.handleMessage(submit, client(1), relay1Addr);
        for (dslabs.framework.testing.MessageEnvelope me :
                new ArrayList<>(relay1Sent)) {
            if (me.message() instanceof DirLookupRequest) {
                directory.handleMessage(me.message(), relay1Addr, directoryAddr);
            }
        }
        for (dslabs.framework.testing.MessageEnvelope me :
                new ArrayList<>(directorySent)) {
            if (me.message() instanceof DirLookupResponse) {
                relay1.handleMessage(me.message(), directoryAddr, relay1Addr);
            }
        }
        for (dslabs.framework.testing.MessageEnvelope me :
                new ArrayList<>(relay1Sent)) {
            if (me.message() instanceof ForwardMessage) {
                relay2.handleMessage(me.message(), relay1Addr, relay2Addr);
            }
        }
        for (dslabs.framework.testing.MessageEnvelope me :
                new ArrayList<>(relay2Sent)) {
            if (me.message() instanceof MailboxAckMessage) {
                relay1.handleMessage(me.message(), relay2Addr, relay1Addr);
            }
        }

        // Second SUBMIT with same envelope_id must be deduplicated by relay1.
        relay1.handleMessage(submit, client(1), relay1Addr);

        long ackCount = relay1Sent.stream()
                .filter(me -> me.message() instanceof RelayAckMessage)
                .filter(me -> ((RelayAckMessage) me.message())
                        .envelopeId().equals(envelopeId))
                .count();
        assertEquals(
                "relay should ACK both submissions idempotently", 2, ackCount);

        // Fetch from the recipient's actual home relay (relay2).
        relay2Sent.clear();
        relay2.handleMessage(
                new FetchMessage(client(2), 0), client(2), relay2Addr);

        List<dslabs.framework.testing.MessageEnvelope> fetchResps =
                relay2Sent.stream()
                        .filter(me -> me.message() instanceof FetchResponseMessage)
                        .collect(java.util.stream.Collectors.toList());
        assertEquals(1, fetchResps.size());

        FetchResponseMessage fetchResp =
                (FetchResponseMessage) fetchResps.get(0).message();
        assertEquals(
                "mailbox must contain exactly one entry despite retransmission",
                1, fetchResp.entries().size());
        assertEquals(envelopeId,
                fetchResp.entries().get(0).envelope().envelopeId());
    }
}
