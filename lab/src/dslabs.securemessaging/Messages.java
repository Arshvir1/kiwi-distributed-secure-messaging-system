package dslabs.securemessaging;

import dslabs.framework.Address;
import dslabs.framework.Message;
import java.io.Serializable;
import java.util.List;
import lombok.Data;

/* =======================================================================
   Client <-> Relay messages (Section 3.2)
   ======================================================================= */

/** Client submits a sealed envelope to its connected relay. */
@Data
class SubmitMessage implements Message {
    private final Envelope envelope;
}

/** Relay confirms durable write to WAL. */
@Data
class RelayAckMessage implements Message {
    private final String envelopeId;
    private final int relaySeq;
}

/** Relay rejects an invalid envelope. */
@Data
class RelayNakMessage implements Message {
    private final String envelopeId;
    private final String errorCode; // INVALID_VERSION, OVERSIZED, TTL_EXPIRED, RATE_LIMITED
}

/** Client requests envelopes from its home relay's mailbox. */
@Data
class FetchMessage implements Message {
    private final Address clientId;
    private final int mailboxCursor; // return entries with seq > cursor
}

/** Home relay returns a batch of mailbox entries. */
@Data
class FetchResponseMessage implements Message {
    private final List<FetchEntry> entries;

    @Data
    static class FetchEntry implements Serializable {
        private final int seq;
        private final Envelope envelope;
    }
}

/** Client acknowledges receipt of a mailbox entry (idempotent). */
@Data
class ClientAckMessage implements Message {
    private final String envelopeId;
    private final int seq;
}

/** Home relay pushes a new envelope to a connected client. */
@Data
class PushMessage implements Message {
    private final Envelope envelope;
    private final int seq;
}

/* =======================================================================
   Relay <-> Relay messages (Section 3.2)
   ======================================================================= */

/** Relay A forwards a sealed envelope to Relay B (the home relay). */
@Data
class ForwardMessage implements Message {
    private final Envelope envelope;
    private final int epoch; // directory fencing token
}

/** Relay B confirms durable mailbox write. */
@Data
class MailboxAckMessage implements Message {
    private final String envelopeId;
    private final int mailboxSeq;
    private final int epoch;
}

/** Relay B rejects the forward. */
@Data
class MailboxNakMessage implements Message {
    private final String envelopeId;
    private final String reason; // NOT_HOME, STORAGE_FULL, EPOCH_STALE
}

/* =======================================================================
   Relay <-> Directory messages (Section 3.2)
   ======================================================================= */

/** Relay looks up a user's home relay. */
@Data
class DirLookupRequest implements Message {
    private final Address recipientId;
    private final String envelopeId; // correlation key
}

/** Directory responds with the home relay assignment. */
@Data
class DirLookupResponse implements Message {
    private final Address recipientId;
    private final Address homeRelay;
    private final int epoch;
}

/** Relay requests assignment of a user to a home relay. */
@Data
class DirAssignRequest implements Message {
    private final Address userId;
    private final Address relayId;
}

/** Directory confirms the assignment. */
@Data
class DirAssignResponse implements Message {
    private final Address userId;
    private final Address relayId;
    private final int epoch;
    private final boolean success;
}
