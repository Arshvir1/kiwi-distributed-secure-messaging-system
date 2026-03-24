package dslabs.securemessaging;

import dslabs.framework.Address;
import dslabs.framework.Application;
import dslabs.framework.Command;
import dslabs.framework.Result;
import java.io.Serializable;
import java.util.List;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.ToString;

/**
 * Application-layer command/result definitions for the messaging system.
 * The relay handles routing; these types drive the Client workload interface.
 */
@ToString
@EqualsAndHashCode
public class MessagingApplication implements Application {

    public MessagingApplication() {}

    public MessagingApplication(MessagingApplication other) {}

    /* --- Commands -------------------------------------------------------- */

    /** Send a text message to a recipient. */
    @Data
    public static final class Send implements Command {
        private final Address recipientId;
        private final String body;
    }

    /** Fetch pending messages from the home relay's mailbox. */
    @Data
    public static final class Fetch implements Command {
        // No parameters — fetches from the client's home relay.
    }

    /* --- Results --------------------------------------------------------- */

    /** Confirms the relay accepted the envelope (RELAY_ACK received). */
    @Data
    public static final class SendOk implements Result {
        // Marker result — no payload.
    }

    /** Returns a list of received messages from the mailbox / push. */
    @Data
    public static final class FetchOk implements Result {
        private final List<ReceivedMessage> messages;
    }

    /** A single received message surfaced to the application layer. */
    @Data
    public static final class ReceivedMessage implements Serializable {
        private final Address senderId;
        private final String body;
    }

    @Override
    public Result execute(Command command) {
        throw new IllegalArgumentException(
                "Use the relay protocol, not direct application execution");
    }
}
