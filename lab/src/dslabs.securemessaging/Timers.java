package dslabs.securemessaging;

import dslabs.framework.Timer;
import lombok.Data;

/* =======================================================================
   Client-side timers (Section 3.4)
   ======================================================================= */

/** Exponential-backoff retry for SUBMIT (500ms, 1s, 2s, ... cap 30s). */
@Data
final class ClientSubmitRetryTimer implements Timer {
    static final int INITIAL_RETRY_MILLIS = 500;
    static final int MAX_RETRY_MILLIS = 30000;
    private final String envelopeId;
    private final int retryCount;
}

/** Retry timer for FETCH when no messages are available yet. */
@Data
final class FetchRetryTimer implements Timer {
    static final int FETCH_RETRY_MILLIS = 500;
}

/** Fires when E2E ACK has not been received within timeout. */
@Data
final class E2EAckTimer implements Timer {
    static final int ACK_TIMEOUT_MILLIS = 300_000; // 5 minutes
    private final String envelopeId;
}

/* =======================================================================
   Relay-side timers (Section 3.4)
   ======================================================================= */

/** Periodic drain of the outbound spool. */
@Data
final class SpoolDrainTimer implements Timer {
    static final int DRAIN_INTERVAL_MILLIS = 1000;
}

/** Periodic reaping of expired mailbox entries. */
@Data
final class MailboxTTLReaperTimer implements Timer {
    static final int REAP_INTERVAL_MILLIS = 60_000;
}

/** Periodic refresh of the directory cache. */
@Data
final class DirectoryRefreshTimer implements Timer {
    static final int REFRESH_INTERVAL_MILLIS = 10_000;
}

/** Bloom filter generation rotation (every 12 hours in production). */
@Data
final class BloomRotationTimer implements Timer {
    static final int ROTATION_INTERVAL_MILLIS = 43_200_000;
}
