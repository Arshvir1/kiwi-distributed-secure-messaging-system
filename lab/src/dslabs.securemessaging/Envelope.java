package dslabs.securemessaging;

import dslabs.framework.Address;
import java.io.Serializable;
import lombok.Data;

/**
 * Wire-format envelope (Section 2.1).
 * Every message transiting the relay mesh is wrapped in an Envelope.
 * Relays route envelopes but never inspect the sealed payload.
 */
@Data
public class Envelope implements Serializable {
    public static final byte VERSION = 0x01;
    public static final int DEFAULT_TTL = 2592000; // 30 days in seconds
    public static final int MAX_CIPHERTEXT_SIZE = 262144; // 256 KiB

    private final byte version;
    private final String envelopeId;       // UUID-like unique ID
    private final Address senderId;        // sender's address
    private final Address recipientId;     // recipient's address
    private final long timestamp;          // informational wall-clock
    private final int ttl;                 // seconds until expiry
    private final String nonce;            // unique nonce per message
    private final CryptoUtils.SealedData payload; // sealed PlaintextPayload
    private final String mac;              // HMAC over header fields
}
