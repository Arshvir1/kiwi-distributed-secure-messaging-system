package dslabs.securemessaging;

import dslabs.framework.Address;
import dslabs.framework.Node;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.HashSet;
import lombok.EqualsAndHashCode;
import lombok.ToString;

/**
 * Relay node — simultaneously acts as Router and Mailbox Server (Section 3.1).
 *
 * Router: accepts envelopes from clients/peers, looks up the recipient's
 *         home relay in the directory cache, forwards or spools.
 * Mailbox Server: manages durable per-user mailboxes for homed users,
 *         serves FETCH requests, processes CLIENT_ACKs, runs TTL expiration.
 *
 * Deduplication uses a two-layer approach: Bloom filter + bounded LRU set
 * (Section 4.1).
 */
@ToString(callSuper = true)
@EqualsAndHashCode(callSuper = true)
public class RelayNode extends Node {

    /* ---- Configuration ------------------------------------------------- */
    private final Address directoryAddress;
    private final Address[] peerRelays;

    /* ---- Durable state (survives crash, Section 2.3) ------------------- */
    private final Map<String, Envelope> wal = new HashMap<>();
    private final Map<Address, List<MailboxEntry>> mailboxes = new HashMap<>();
    private final List<SpoolEntry> outboundSpool = new ArrayList<>();

    /* ---- Volatile state (rebuilt on recovery) -------------------------- */
    private BloomFilter dedupBloomCurrent;
    private BloomFilter dedupBloomPrevious;
    private LRUSet<String> dedupExact;
    private final Map<Address, Address> directoryCache = new HashMap<>();
    private final Map<Address, Integer> directoryCacheEpoch = new HashMap<>();
    private final Set<Address> connectedClients = new HashSet<>();

    /* ---- Counters ------------------------------------------------------ */
    private int relaySeq = 0;
    private final Map<Address, Integer> mailboxSeqCounters = new HashMap<>();

    /* ---- Pending directory lookups -------------------------------------- */
    private final Map<Address, List<Envelope>> pendingLookups = new HashMap<>();

    /* ---- Deterministic timestamp counter -------------------------------- */
    private long tsCounter = 0;

    /* ==================================================================== */

    public RelayNode(Address address, Address directoryAddress,
                     Address[] peerRelays) {
        super(address);
        this.directoryAddress = directoryAddress;
        this.peerRelays = peerRelays;
    }

    @Override
    public void init() {
        dedupBloomCurrent  = new BloomFilter(10_000, 7);
        dedupBloomPrevious = new BloomFilter(10_000, 7);
        dedupExact         = new LRUSet<>(10_000);

        // Start periodic relay timers
        set(new SpoolDrainTimer(), SpoolDrainTimer.DRAIN_INTERVAL_MILLIS);
        set(new MailboxTTLReaperTimer(),
                MailboxTTLReaperTimer.REAP_INTERVAL_MILLIS);
        set(new DirectoryRefreshTimer(),
                DirectoryRefreshTimer.REFRESH_INTERVAL_MILLIS);
        set(new BloomRotationTimer(),
                BloomRotationTimer.ROTATION_INTERVAL_MILLIS);
    }

    /* ====================================================================
       Client → Relay handlers
       ==================================================================== */

    /** Phase 1 — SUBMIT: validate, dedup, WAL-write, ACK, route. */
    private void handleSubmitMessage(SubmitMessage m, Address sender) {
        Envelope env = m.envelope();

        // --- Validate envelope (Section 3.3 Phase 1 step 5) ---
        if (env.version() != Envelope.VERSION) {
            send(new RelayNakMessage(env.envelopeId(), "INVALID_VERSION"),
                    sender);
            return;
        }
        if (env.ttl() <= 0) {
            send(new RelayNakMessage(env.envelopeId(), "TTL_EXPIRED"),
                    sender);
            return;
        }

        // --- Dedup (Section 4.1) ---
        if (isDuplicate(env.envelopeId())) {
            // Idempotent ACK for retransmissions
            send(new RelayAckMessage(env.envelopeId(), relaySeq), sender);
            return;
        }

        // --- Write to WAL ---
        wal.put(env.envelopeId(), env);
        dedupBloomCurrent.add(env.envelopeId());
        dedupExact.add(env.envelopeId());

        // Track sender as connected
        connectedClients.add(sender);

        // --- ACK ---
        relaySeq++;
        send(new RelayAckMessage(env.envelopeId(), relaySeq), sender);

        // --- Route (Phase 2) ---
        routeEnvelope(env);
    }

    /** Phase 4 — FETCH: return mailbox entries after cursor. */
    private void handleFetchMessage(FetchMessage m, Address sender) {
        connectedClients.add(sender);

        List<MailboxEntry> entries =
                mailboxes.getOrDefault(m.clientId(), Collections.emptyList());
        List<FetchResponseMessage.FetchEntry> batch = new ArrayList<>();

        for (MailboxEntry entry : entries) {
            if (entry.seq() > m.mailboxCursor() && !entry.delivered()) {
                batch.add(new FetchResponseMessage.FetchEntry(
                        entry.seq(), entry.envelope()));
                if (batch.size() >= 100) break; // batch limit
            }
        }
        send(new FetchResponseMessage(batch), sender);
    }

    /** Phase 4 — CLIENT_ACK: mark envelope as delivered (idempotent). */
    private void handleClientAckMessage(ClientAckMessage m, Address sender) {
        for (List<MailboxEntry> entries : mailboxes.values()) {
            for (MailboxEntry entry : entries) {
                if (entry.envelopeId().equals(m.envelopeId())) {
                    entry.delivered(true);
                    return;
                }
            }
        }
    }

    /* ====================================================================
       Relay → Relay handlers
       ==================================================================== */

    /** Phase 2/3 — FORWARD: dedup, deliver to mailbox, ACK back. */
    private void handleForwardMessage(ForwardMessage m, Address sender) {
        Envelope env = m.envelope();

        if (isDuplicate(env.envelopeId())) {
            // Already delivered — idempotent ACK
            int epoch = directoryCacheEpoch.getOrDefault(
                    env.recipientId(), 0);
            send(new MailboxAckMessage(env.envelopeId(), 0, epoch), sender);
            return;
        }

        dedupBloomCurrent.add(env.envelopeId());
        dedupExact.add(env.envelopeId());
        wal.put(env.envelopeId(), env);

        int seq = deliverToMailbox(env);

        int epoch = directoryCacheEpoch.getOrDefault(
                env.recipientId(), 0);
        send(new MailboxAckMessage(env.envelopeId(), seq, epoch), sender);
    }

    /** MAILBOX_ACK: remove envelope from outbound spool. */
    private void handleMailboxAckMessage(MailboxAckMessage m, Address sender) {
        outboundSpool.removeIf(
                e -> e.envelopeId().equals(m.envelopeId()));
    }

    /** MAILBOX_NAK: handle routing failures (Section 3.3 Phase 2 step 5). */
    private void handleMailboxNakMessage(MailboxNakMessage m, Address sender) {
        if ("NOT_HOME".equals(m.reason()) ||
                "EPOCH_STALE".equals(m.reason())) {
            // Force directory re-lookup for the affected envelope
            for (SpoolEntry entry : outboundSpool) {
                if (entry.envelopeId().equals(m.envelopeId())) {
                    Address recipientId = entry.envelope().recipientId();
                    directoryCache.remove(recipientId);
                    send(new DirLookupRequest(recipientId,
                            entry.envelopeId()), directoryAddress);
                    break;
                }
            }
        }
    }

    /* ====================================================================
       Directory response handlers
       ==================================================================== */

    private void handleDirLookupResponse(DirLookupResponse m, Address sender) {
        if (m.homeRelay() != null) {
            directoryCache.put(m.recipientId(), m.homeRelay());
            directoryCacheEpoch.put(m.recipientId(), m.epoch());

            // Drain any envelopes waiting for this lookup
            List<Envelope> pending = pendingLookups.remove(m.recipientId());
            if (pending != null) {
                for (Envelope env : pending) {
                    if (m.homeRelay().equals(address())) {
                        deliverToMailbox(env);
                    } else {
                        routeToRelay(env, m.homeRelay(), m.epoch());
                    }
                }
            }
        }
    }

    private void handleDirAssignResponse(DirAssignResponse m, Address sender) {
        if (m.success()) {
            directoryCache.put(m.userId(), m.relayId());
            directoryCacheEpoch.put(m.userId(), m.epoch());
        }
    }

    /* ====================================================================
       Timer handlers (Section 3.4)
       ==================================================================== */

    /** SpoolDrainTimer — retry forwarding spooled envelopes. */
    private void onSpoolDrainTimer(SpoolDrainTimer t) {
        // Minimal fix for Issue #3:
        // remove expired spool entries, but otherwise preserve the original
        // eager-retry behavior exactly.

        outboundSpool.removeIf(
                entry -> (tsCounter - entry.createdAt()) > entry.envelope().ttl());

        for (SpoolEntry entry : new ArrayList<>(outboundSpool)) {
            Address dest = directoryCache.get(entry.envelope().recipientId());
            if (dest != null) {
                int epoch = directoryCacheEpoch.getOrDefault(
                        entry.envelope().recipientId(), 0);
                send(new ForwardMessage(entry.envelope(), epoch), dest);
                entry.attemptCount(entry.attemptCount() + 1);
            } else {
                // Still don't know the home relay — re-request
                send(new DirLookupRequest(
                                entry.envelope().recipientId(),
                                entry.envelopeId()),
                        directoryAddress);
            }
        }

        set(new SpoolDrainTimer(), SpoolDrainTimer.DRAIN_INTERVAL_MILLIS);
    }

    /** MailboxTTLReaperTimer — garbage-collect delivered entries (Section 9). */
    private void onMailboxTTLReaperTimer(MailboxTTLReaperTimer t) {
        for (List<MailboxEntry> entries : mailboxes.values()) {
            entries.removeIf(MailboxEntry::delivered);
        }
        set(new MailboxTTLReaperTimer(),
                MailboxTTLReaperTimer.REAP_INTERVAL_MILLIS);
    }

    /** DirectoryRefreshTimer — refresh cached user -> home-relay mappings. */
    private void onDirectoryRefreshTimer(DirectoryRefreshTimer t) {
        for (Address recipientId : new ArrayList<>(directoryCache.keySet())) {
            send(new DirLookupRequest(recipientId, "refresh:" + recipientId),
                    directoryAddress);
        }
        set(new DirectoryRefreshTimer(),
                DirectoryRefreshTimer.REFRESH_INTERVAL_MILLIS);
    }

    /** BloomRotationTimer — rotate Bloom filter generations. */
    private void onBloomRotationTimer(BloomRotationTimer t) {
        dedupBloomPrevious = dedupBloomCurrent;
        dedupBloomCurrent = new BloomFilter(10_000, 7);

        set(new BloomRotationTimer(),
                BloomRotationTimer.ROTATION_INTERVAL_MILLIS);
    }

    /* ====================================================================
       Internal helpers
       ==================================================================== */

    /**
     * Two-layer dedup check (Section 4.1):
     *   1. Bloom filter (both generations) — false negatives impossible
     *   2. Exact LRU set — eliminates false positives
     */
    private boolean isDuplicate(String envelopeId) {
        if (dedupBloomCurrent.mightContain(envelopeId) ||
                dedupBloomPrevious.mightContain(envelopeId)) {
            return dedupExact.contains(envelopeId);
        }
        return false;
    }

    /** Route an envelope to the correct home relay or deliver locally. */
    private void routeEnvelope(Envelope env) {
        Address recipientId = env.recipientId();
        Address homeRelay = directoryCache.get(recipientId);

        if (homeRelay == null) {
            // Unknown home relay — request from directory, spool envelope
            pendingLookups
                    .computeIfAbsent(recipientId, k -> new ArrayList<>())
                    .add(env);
            send(new DirLookupRequest(recipientId, env.envelopeId()),
                    directoryAddress);
            return;
        }

        int epoch = directoryCacheEpoch.getOrDefault(recipientId, 0);

        if (homeRelay.equals(address())) {
            // Local delivery — skip the network hop
            deliverToMailbox(env);
        } else {
            routeToRelay(env, homeRelay, epoch);
        }
    }

    /** Forward an envelope to a remote home relay, with spool tracking. */
    private void routeToRelay(Envelope env, Address destRelay, int epoch) {
        // Track in spool so we can retry if MAILBOX_ACK doesn't come
        outboundSpool.add(new SpoolEntry(
                env.envelopeId(), destRelay, env, tsCounter++));
        send(new ForwardMessage(env, epoch), destRelay);
    }

    /** Append envelope to the recipient's mailbox and push if connected. */
    private int deliverToMailbox(Envelope env) {
        Address recipientId = env.recipientId();
        int seq = mailboxSeqCounters.getOrDefault(recipientId, 0) + 1;
        mailboxSeqCounters.put(recipientId, seq);

        mailboxes.computeIfAbsent(recipientId, k -> new ArrayList<>())
                 .add(new MailboxEntry(
                         seq, env.envelopeId(), env, tsCounter++));

        // Push delivery to connected client (Section 3.3 Phase 4 step 1)
        if (connectedClients.contains(recipientId)) {
            send(new PushMessage(env, seq), recipientId);
        }
        return seq;
    }
}
