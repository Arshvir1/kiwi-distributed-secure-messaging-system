package dslabs.securemessaging;

import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import lombok.Data;

/**
 * Cryptographic utility methods for the secure messaging protocol.
 * Uses real SHA-256 and HMAC-SHA256 from the JDK.
 * Encryption is simulated (seal/unseal) since the relay mesh operates
 * in-process for dslabs testing — the MAC provides integrity verification.
 */
public final class CryptoUtils {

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
     * Simulates authenticated encryption (seal).
     * Stores the plaintext as-is and computes a real HMAC-SHA256 MAC.
     * In production this would be XChaCha20-Poly1305.
     */
    public static SealedData seal(String plaintext, String key) {
        String mac = hmacSha256(key, plaintext);
        return new SealedData(plaintext, mac);
    }

    /**
     * Verifies MAC and returns plaintext. Returns null on MAC failure.
     */
    public static String unseal(SealedData sealed, String key) {
        String expectedMac = hmacSha256(key, sealed.data());
        if (expectedMac.equals(sealed.mac())) {
            return sealed.data();
        }
        return null;
    }

    private static String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    /** Sealed (authenticated) data container. */
    @Data
    public static class SealedData implements Serializable {
        private final String data;
        private final String mac;
    }
}
