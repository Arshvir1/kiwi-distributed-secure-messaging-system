package dslabs.securemessaging;

import java.io.Serializable;
import lombok.Data;

/**
 * Plaintext payload inside the envelope's ciphertext field (Section 2.2).
 * After decryption the client parses this structure.
 */
@Data
public class PlaintextPayload implements Serializable {
    public static final byte MSG_TEXT = 0x01;
    public static final byte MSG_MEDIA_REF = 0x02;
    public static final byte MSG_E2E_ACK = 0x03;
    public static final byte MSG_READ_RECEIPT = 0x04;

    private final byte msgType;
    private final String chainHash;
    private final String body;

    /**
     * Serialize to a string for sealing.
     * Uses "|" delimiter — body is the last field so it can contain "|".
     */
    public String serialize() {
        return msgType + "|" + chainHash + "|" + body;
    }

    /** Deserialize from the sealed string representation. */
    public static PlaintextPayload deserialize(String s) {
        String[] parts = s.split("\\|", 3);
        return new PlaintextPayload(
                Byte.parseByte(parts[0]), parts[1], parts[2]);
    }
}
