package dslabs.securemessaging;

import java.io.Serializable;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import lombok.Data;
import org.bouncycastle.crypto.engines.ChaCha7539Engine;
import org.bouncycastle.crypto.modes.ChaCha20Poly1305;
import org.bouncycastle.crypto.params.KeyParameter;
import org.bouncycastle.crypto.params.ParametersWithIV;

/**
 * Cryptographic utility methods for the secure messaging protocol.
 * Uses real SHA-256 and HMAC-SHA256 from the JDK.
 * Encryption is simulated (seal/unseal) since the relay mesh operates
 * in-process for dslabs testing — the MAC provides integrity verification.
 *
 * Updated: encryption now uses real ChaCha20-Poly1305 (Bouncy Castle)
 * for authenticated encryption with AAD binding envelope headers to the
 * ciphertext. The simulated encryption note above is no longer accurate —
 * see DESIGN_NOTES.md for the full explanation.
 */
public final class CryptoUtils {
    private static final SecureRandom RANDOM = new SecureRandom();

    private CryptoUtils() {}

    /** SHA-256 hash of a string. */
    public static String sha256(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(input.getBytes(StandardCharsets.UTF_8));
            return bytesToHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException(e);
        }
    }

    /** HMAC-SHA256 keyed hash. */
    public static String hmacSha256(String key, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            SecretKeySpec spec = new SecretKeySpec(
                    key.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
            mac.init(spec);
            byte[] hash = mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
            return bytesToHex(hash);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * Derives a symmetric shared secret from two client IDs.
     * sharedSecret(a, b) == sharedSecret(b, a).
     */
    public static String deriveSharedSecret(String clientIdA, String clientIdB) {
        String ordered = clientIdA.compareTo(clientIdB) <= 0
                ? clientIdA + ":" + clientIdB
                : clientIdB + ":" + clientIdA;
        return sha256(ordered);
    }

    /** Initial chain hash for a new conversation: HMAC(sharedSecret, "init"). */
    public static String initChainHash(String sharedSecret) {
        return hmacSha256(sharedSecret, "init");
    }

    /** Next chain hash: HMAC-SHA256(prevChainHash, body). */
    public static String nextChainHash(String prevChainHash, String body) {
        return hmacSha256(prevChainHash, body);
    }

    /**
     * Constructs the Associated Authenticated Data (AAD) byte array for an envelope.
     * This binds the envelope metadata to the ciphertext to prevent tampering.
     * Follows the format specified in the design doc
     */
    public static byte[] buildAAD(int version, String envelopeId, String senderId, 
                                String recipientId, long timestamp, int ttl) {
        String aadString = String.format("%d|%s|%s|%s|%d|%d", 
                version, envelopeId, senderId, recipientId, timestamp, ttl);
        return aadString.getBytes(StandardCharsets.UTF_8);
    }

    public static SealedData seal(String plaintext, String keyHex) {
        return CryptoUtils.seal(plaintext, keyHex, null);
    }

    /**
     * Authenticated Encryption using XChaCha20-Poly1305.
     * @param plaintext The message to encrypt
     * @param keyString A hex or raw string key (will be hashed to 256-bit)
     */
    public static SealedData seal(String plaintext, String keyHex, byte[] associatedData) {
        try {
            byte[] key = hexToBytes(keyHex);
            byte[] nonce = new byte[12]; 
            RANDOM.nextBytes(nonce);

            ChaCha20Poly1305 cipher = new ChaCha20Poly1305();
            cipher.init(true, new ParametersWithIV(new KeyParameter(key), nonce));
            
            if (associatedData != null) {
                cipher.processAADBytes(associatedData, 0, associatedData.length);
            }

            byte[] input = plaintext.getBytes(StandardCharsets.UTF_8);
            // getOutputSize includes the 16 bytes for the Poly1305 tag
            byte[] out = new byte[cipher.getOutputSize(input.length)];
            
            int len = cipher.processBytes(input, 0, input.length, out, 0);
            len += cipher.doFinal(out, len); // Important: add the tag to the buffer

            return new SealedData(bytesToHex(out), bytesToHex(nonce));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    public static String unseal(SealedData sealedData, String keyHex) {
        return CryptoUtils.unseal(sealedData, keyHex, null);
    } 

    /**
     * Decrypts and verifies integrity. Returns null if MAC/Tag is invalid.
     */
    public static String unseal(SealedData sealed, String keyHex, byte[] associatedData) {
        try {
            byte[] key = hexToBytes(keyHex);
            byte[] nonce = hexToBytes(sealed.nonce());
            byte[] ciphertextWithTag = hexToBytes(sealed.ciphertext()); // This contains the tag

            ChaCha20Poly1305 cipher = new ChaCha20Poly1305();
            cipher.init(false, new ParametersWithIV(new KeyParameter(key), nonce));

            if (associatedData != null) {
                cipher.processAADBytes(associatedData, 0, associatedData.length);
            }

            // Output size for decryption is ciphertext length MINUS the 16-byte tag
            byte[] out = new byte[cipher.getOutputSize(ciphertextWithTag.length)];
            
            int len = cipher.processBytes(ciphertextWithTag, 0, ciphertextWithTag.length, out, 0);
            
            // doFinal is where the Poly1305 MAC is actually checked!
            // If the tag is wrong, this throws an InvalidCipherTextException
            len += cipher.doFinal(out, len);

            return new String(out, 0, len, StandardCharsets.UTF_8);
        } catch (org.bouncycastle.crypto.InvalidCipherTextException | org.bouncycastle.crypto.DataLengthException e) {
            // MAC failure or tag mismatch returns null per test requirements
            return null;
        } catch (Exception e) {
            // can optionally log if needed
            return null;
        }
    }

    private static byte[] hexToBytes(String hex) {
        if (hex == null || hex.length() % 2 != 0) {
            throw new IllegalArgumentException("Hex string must be non-null and even length " + hex);
        }
        int len = hex.length();
        byte[] data = new byte[len / 2];
        for (int i = 0; i < len; i += 2) {
            int firstDigit = Character.digit(hex.charAt(i), 16);
            int secondDigit = Character.digit(hex.charAt(i + 1), 16);
            if (firstDigit == -1 || secondDigit == -1) {
                throw new IllegalArgumentException("Invalid hexadecimal character in: " + hex);
            }
            data[i / 2] = (byte) ((firstDigit << 4) + secondDigit);
        }
        return data;
    }

    public static String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    /** Sealed (authenticated) data container. */
    @Data
    public static class SealedData implements Serializable {
        private final String ciphertext;
        private final String nonce;
    }
}
