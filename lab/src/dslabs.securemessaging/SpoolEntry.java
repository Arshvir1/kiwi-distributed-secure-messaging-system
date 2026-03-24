package dslabs.securemessaging;

import dslabs.framework.Address;
import java.io.Serializable;
import lombok.Data;

/**
 * An entry in the relay's outbound spool (Section 2.3).
 * Represents an envelope that could not be forwarded and awaits retry.
 */
@Data
public class SpoolEntry implements Serializable {
    private final String envelopeId;
    private final Address destRelay;
    private final Envelope envelope;
    private final long createdAt;
    // mutable retry state
    private int attemptCount;
    private long nextRetryAt;
}
