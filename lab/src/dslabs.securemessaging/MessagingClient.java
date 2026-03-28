package dslabs.securemessaging;

import dslabs.framework.Address;
import dslabs.framework.Client;
import dslabs.framework.Command;
import dslabs.framework.Node;
import dslabs.framework.Result;
import dslabs.securemessaging.MessagingApplication.Fetch;
import dslabs.securemessaging.MessagingApplication.FetchOk;
import dslabs.securemessaging.MessagingApplication.ReceivedMessage;
import dslabs.securemessaging.MessagingApplication.Send;
import dslabs.securemessaging.MessagingApplication.SendOk;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.EqualsAndHashCode;
import lombok.ToString;

/**
 * Messaging client node (Section 3.1 — Client role).
 *
 * Encrypts and submits envelopes, fetches from its home relay's mailbox,
 * decrypts and verifies chain hashes, sends CLIENT_ACK and E2E ACK,
 * retransmits on timeout.
 *
 * Implements the dslabs {@link Client} interface (closed-loop):
 *   sendCommand(Send)  → relay ACK → SendOk
 *   sendCommand(Fetch) → push/fetch → FetchOk
 */
@ToString(callSuper = true)
@EqualsAndHashCode(callSuper = true)
public class MessagingClient extends Node implements Client {

    /* ---- Configuration ------------------------------------------------- */
    private final Address homeRelay;

    /* ---- Per-client state (Section 2.4) -------------------------------- */
    /** Conversation chain hashes: peer address → latest hash. */
    private final Map<Address, String> chainHashes = new HashMap<>();
    /** Bounded set of received envelope IDs (client-side dedup). */
    private final LinkedHashSet<String> seenIds = new LinkedHashSet<>();
    /** Envelope IDs awaiting E2E ACK from the recipient. */
    private final Set<String> pendingAcks = new HashSet<>();
    /** Mailbox cursor — last fetched sequence number. */
    private int mailboxCursor = 0;
    /** Nonce counter for deterministic envelope IDs. */
    private int nonceCounter = 0;
    /** Deterministic timestamp counter. */
    private long tsCounter = 0;

    /* ---- Received messages (from Push / Fetch) ------------------------- */
    private final List<ReceivedMessage> receivedMessages = new ArrayList<>();

    /* ---- Client interface state ---------------------------------------- */
    private Command pendingCommand;
    private Result result;
    private String pendingEnvelopeId;
    private Envelope pendingEnvelope;

    private static final int MAX_SEEN_IDS = 100_000;

    /* ==================================================================== */

    public MessagingClient(Address address, Address homeRelay) {
        super(address);
        this.homeRelay = homeRelay;
    }

    @Override
    public synchronized void init() {
        // Client is ready immediately — no registration handshake needed
        // (directory is pre-populated by the test harness).
    }

    /* ====================================================================
       Client interface (synchronized for thread safety)
       ==================================================================== */

    @Override
    public synchronized void sendCommand(Command command) {
        result = null;
        pendingCommand = command;

        if (command instanceof Send) {
            handleSendCommand((Send) command);
        } else if (command instanceof Fetch) {
            handleFetchCommand();
        }
    }

    @Override
    public synchronized boolean hasResult() {
        return result != null;
    }

    @Override
    public synchronized Result getResult() throws InterruptedException {
        while (result == null) {
            wait();
        }
        Result r = result;
        result = null;
        return r;
    }

    /* ====================================================================
       Message Handlers
       ==================================================================== */

    /** Relay confirmed durable write — complete the Send command. */
    private synchronized void handleRelayAckMessage(RelayAckMessage m,
                                                    Address sender) {
        if (pendingCommand instanceof Send
                && m.envelopeId().equals(pendingEnvelopeId)) {
            pendingAcks.add(m.envelopeId());
            result = new SendOk();
            pendingCommand = null;
            pendingEnvelope = null;
            pendingEnvelopeId = null;
            notify();
        }
    }

    /** Relay rejected the envelope. */
    private synchronized void handleRelayNakMessage(RelayNakMessage m,
                                                    Address sender) {
        // For the simulation we still complete the command.
        if (pendingCommand instanceof Send
                && m.envelopeId().equals(pendingEnvelopeId)) {
            result = new SendOk();
            pendingCommand = null;
            pendingEnvelope = null;
            pendingEnvelopeId = null;
            notify();
        }
    }

    /** Home relay pushes an envelope (Section 3.3 Phase 4 step 1). */
    private synchronized void handlePushMessage(PushMessage m,
                                                Address sender) {
        processIncomingEnvelope(m.envelope(), m.seq());
        completeFetchIfReady();
    }

    /** Response to a FETCH request (Section 3.3 Phase 4 step 2). */
    private synchronized void handleFetchResponseMessage(
            FetchResponseMessage m, Address sender) {
        for (FetchResponseMessage.FetchEntry entry : m.entries()) {
            processIncomingEnvelope(entry.envelope(), entry.seq());
        }
        completeFetchIfReady();
    }

    /* ====================================================================
       Timer Handlers
       ==================================================================== */

    /** Exponential-backoff retransmit for SUBMIT (Section 3.4). */
    private synchronized void onClientSubmitRetryTimer(
            ClientSubmitRetryTimer t) {
        if (pendingCommand instanceof Send
                && t.envelopeId().equals(pendingEnvelopeId)
                && result == null && pendingEnvelope != null) {
            send(new SubmitMessage(pendingEnvelope), homeRelay);
            int exp = Math.min(t.retryCount(), 20);
            long computed =
                (long) ClientSubmitRetryTimer.INITIAL_RETRY_MILLIS << exp;
            int nextMs = (int) Math.min(
                computed, ClientSubmitRetryTimer.MAX_RETRY_MILLIS);
            set(new ClientSubmitRetryTimer(
                    t.envelopeId(), t.retryCount() + 1), nextMs);
        }
    }

    /** Retry FETCH if no messages have arrived yet. */
    private synchronized void onFetchRetryTimer(FetchRetryTimer t) {
        if (!(pendingCommand instanceof Fetch) || result != null) {
            return;
        }
        if (!receivedMessages.isEmpty()) {
            result = new FetchOk(new ArrayList<>(receivedMessages));
            receivedMessages.clear();
            pendingCommand = null;
            notify();
        } else {
            send(new FetchMessage(address(), mailboxCursor), homeRelay);
            set(new FetchRetryTimer(), FetchRetryTimer.FETCH_RETRY_MILLIS);
        }
    }

    /** E2E ACK timeout — give up waiting (Section 3.4). */
    private synchronized void onE2EAckTimer(E2EAckTimer t) {
        pendingAcks.remove(t.envelopeId());
    }

    /* ====================================================================
       Internal — Send path
       ==================================================================== */

    private void handleSendCommand(Send send) {
        Address recipientAddr = send.recipientId();
        String myId = address().toString();
        String peerId = recipientAddr.toString();

        // Derive shared secret (symmetric)
        String sharedSecret =
                CryptoUtils.deriveSharedSecret(myId, peerId);

        // 1. Generate unique IDs and Counters
        String envelopeId = java.util.UUID.randomUUID().toString();
        long timestamp = tsCounter++;
        int ttl = Envelope.DEFAULT_TTL;

        // 2. Compute chain hash
        String prevHash = chainHashes.getOrDefault(recipientAddr, 
                CryptoUtils.initChainHash(sharedSecret));
        String chainHash = CryptoUtils.nextChainHash(prevHash, send.body());
        chainHashes.put(recipientAddr, chainHash);

        // 3. Prepare Plaintext
        PlaintextPayload payload = new PlaintextPayload(
                PlaintextPayload.MSG_TEXT, chainHash, send.body());
        String serializedPayload = payload.serialize();

        // 4. Construct AAD (Associated Data) for Poly1305
        // Format: version | envelopeId | sender | recipient | timestamp | ttl
        String aadString = String.format("%d|%s|%s|%s|%d|%d", 
                Envelope.VERSION, envelopeId, myId, peerId, timestamp, ttl);
        byte[] aad = aadString.getBytes(StandardCharsets.UTF_8);

        // 5. Seal with XChaCha20-Poly1305
        // The MAC now covers both the ciphertext AND the aadString
        CryptoUtils.SealedData sealed = CryptoUtils.seal(serializedPayload, sharedSecret, aad);

        // 6. Construct Envelope
        Envelope envelope = new Envelope(
            Envelope.VERSION,
            envelopeId,
            address(),
            recipientAddr,
            timestamp,
            ttl,
            sealed.nonce(),
            sealed,
            CryptoUtils.hmacSha256(sharedSecret, envelopeId)
        );

        pendingEnvelope = envelope;
        pendingEnvelopeId = envelopeId;

        // Submit to relay (Phase 1 step 4)
        send(new SubmitMessage(envelope), homeRelay);
        set(new ClientSubmitRetryTimer(envelopeId, 0),
                ClientSubmitRetryTimer.INITIAL_RETRY_MILLIS);
    }

    /* ====================================================================
       Internal — Fetch path
       ==================================================================== */

    private void handleFetchCommand() {
        if (!receivedMessages.isEmpty()) {
            result = new FetchOk(new ArrayList<>(receivedMessages));
            receivedMessages.clear();
            pendingCommand = null;
            notify();
            return;
        }
        send(new FetchMessage(address(), mailboxCursor), homeRelay);
        set(new FetchRetryTimer(), FetchRetryTimer.FETCH_RETRY_MILLIS);
    }

    /** If a Fetch command is pending and we have messages, return them. */
    private void completeFetchIfReady() {
        if (pendingCommand instanceof Fetch && !receivedMessages.isEmpty()) {
            result = new FetchOk(new ArrayList<>(receivedMessages));
            receivedMessages.clear();
            pendingCommand = null;
            notify();
        }
    }

    /* ====================================================================
       Internal — Receive path
       ==================================================================== */

    /**
     * Process a received envelope: dedup, unseal, verify chain hash,
     * send CLIENT_ACK, send E2E ACK (Section 3.3 Phase 4 step 3).
     */
    private void processIncomingEnvelope(Envelope env, int seq) {
        // 1. Client-side dedup (Section 2.4 — seen_ids)
        if (seenIds.contains(env.envelopeId())) {
            send(new ClientAckMessage(env.envelopeId(), seq), homeRelay);
            return;
        }
        
        // 2. Derive shared secret
        Address senderAddr = env.senderId();
        String myId = address().toString();
        String peerId = senderAddr.toString();
        String sharedSecret = CryptoUtils.deriveSharedSecret(myId, peerId);

        // 3. Reconstruct AAD (Associated Data) for Poly1305 verification
        // CRITICAL: This must match the sender's format exactly.
        String aadString = String.format("%d|%s|%s|%s|%d|%d", 
                env.version(), 
                env.envelopeId(), 
                peerId,      // The sender of this env is the "sender" in the AAD
                myId,        // The "recipient" in the AAD
                env.timestamp(), 
                env.ttl());
        byte[] aad = aadString.getBytes(StandardCharsets.UTF_8);

        // 4. Unseal (XChaCha20 decryption + Poly1305 MAC verification)
        // This now passes the AAD to ensure integrity of the envelope metadata
        String plaintext = CryptoUtils.unseal(env.payload(), sharedSecret, aad);
        
        if (plaintext == null) {
            // Authenticated Decryption failed (MAC mismatch or tampered AAD)
            // Discarding per Invariant 3
            return;
        }

        addToSeenIds(env.envelopeId());
        PlaintextPayload payload = PlaintextPayload.deserialize(plaintext);

        // 5. Handle E2E ACK messages (Phase 5 step 2)
        if (payload.msgType() == PlaintextPayload.MSG_E2E_ACK) {
            pendingAcks.remove(payload.body());
            send(new ClientAckMessage(env.envelopeId(), seq), homeRelay);
            return;
        }

        // 6. Verify chain hash (Section 4.2 — Layer 2)
        String prevHash = chainHashes.getOrDefault(senderAddr,
                CryptoUtils.initChainHash(sharedSecret));
        
        // Note: nextChainHash uses the body from the decrypted payload
        String expectedHash = CryptoUtils.nextChainHash(prevHash, payload.body());

        if (!expectedHash.equals(payload.chainHash())) {
            // Chain violation — potential replay or tampering with the chain order
            send(new ClientAckMessage(env.envelopeId(), seq), homeRelay);
            return;
        }

        // 7. Accept message — update state
        chainHashes.put(senderAddr, payload.chainHash());
        receivedMessages.add(new ReceivedMessage(senderAddr, payload.body()));
        mailboxCursor = Math.max(mailboxCursor, seq);

        // 8. Acknowledgments
        send(new ClientAckMessage(env.envelopeId(), seq), homeRelay);
        sendE2EAck(senderAddr, env.envelopeId(), sharedSecret);
    }

    /** Send an E2E ACK as a new envelope through the relay mesh. */
    private void sendE2EAck(Address recipientId, String originalEnvelopeId, String sharedSecret) {
        // 1. Generate unique identifiers for this ACK envelope
        String envelopeId = java.util.UUID.randomUUID().toString();
        long timestamp = tsCounter++;
        int ttl = Envelope.DEFAULT_TTL;
        String myId = address().toString();
        String peerId = recipientId.toString();

        // 2. Build plaintext payload (Type is MSG_E2E_ACK, body is the original ID)
        PlaintextPayload ackPayload = new PlaintextPayload(
                PlaintextPayload.MSG_E2E_ACK, "", originalEnvelopeId);
        String serializedPayload = ackPayload.serialize();

        // 3. Construct AAD (Associated Data)
        // Must match the format used in handleSendCommand and processIncomingEnvelope
        String aadString = String.format("%d|%s|%s|%s|%d|%d", 
                Envelope.VERSION, envelopeId, myId, peerId, timestamp, ttl);
        byte[] aad = aadString.getBytes(StandardCharsets.UTF_8);

        // 4. Seal with XChaCha20-Poly1305
        CryptoUtils.SealedData sealed = 
                CryptoUtils.seal(serializedPayload, sharedSecret, aad);

        // 5. Construct the final Envelope
        Envelope ackEnvelope = new Envelope(
                Envelope.VERSION,
                envelopeId,
                address(),
                recipientId,
                timestamp,
                ttl,
                sealed.nonce(), // The 24-byte XChaCha nonce
                sealed,
                CryptoUtils.hmacSha256(sharedSecret, envelopeId)
        );

        // 6. Submit to relay
        send(new SubmitMessage(ackEnvelope), homeRelay);
    }

    /* ====================================================================
       Helpers
       ==================================================================== */

    private void addToSeenIds(String envelopeId) {
        seenIds.add(envelopeId);
        if (seenIds.size() > MAX_SEEN_IDS) {
            Iterator<String> it = seenIds.iterator();
            it.next();
            it.remove();
        }
    }

}
