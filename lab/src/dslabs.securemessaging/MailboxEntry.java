package dslabs.securemessaging;

import java.io.Serializable;
import lombok.Data;

/**
 * A single entry in a user's mailbox on their home relay (Section 2.3).
 * Each entry has a monotonically increasing sequence number.
 */
@Data
public class MailboxEntry implements Serializable {
    private final int seq;
    private final String envelopeId;
    private final Envelope envelope;
    private final long receivedAt;
    // mutable — set to true when CLIENT_ACK received
    private boolean delivered;
}
