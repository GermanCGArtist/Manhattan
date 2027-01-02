package dev.manhattan.fleet.botlogin;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;

/**
 * The answer a Fleet bot gives to the server's login challenge: HMAC-SHA256 with the shared secret over
 * {@code LABEL | name length (1 byte) | name | nonce (32) | session hash}. The session hash is Minecraft's own
 * login digest: 20 bytes over the server's key and this connection's AES key, since 26.4 the 32 bytes the client signs the
 * key exchange with. So an answer is worthless on any other connection, a
 * relay in the middle included. Free of Minecraft types; the Rust side is {@code fleet_bot_proof}.
 */
public final class BotProof {
    public static final int VERSION = 1;
    public static final int NONCE_BYTES = 32;
    /** In 26.3, and since 26.4. */
    private static final int OLD_HASH_BYTES = 20, HASH_BYTES = 32;
    public static final int PROOF_BYTES = 32;
    private static final byte[] LABEL = "manhattan-bot-v1".getBytes(StandardCharsets.US_ASCII);

    private BotProof() {}

    public static byte[] compute(byte[] secret, String name, byte[] nonce, byte[] sessionHash) {
        byte[] n = name.getBytes(StandardCharsets.UTF_8);
        if (n.length == 0 || n.length > 255 || nonce.length != NONCE_BYTES || (sessionHash.length != OLD_HASH_BYTES && sessionHash.length != HASH_BYTES)) {
            throw new IllegalArgumentException("bad bot login proof input");
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            mac.update(LABEL);
            mac.update((byte) n.length);
            mac.update(n);
            mac.update(nonce);
            mac.update(sessionHash);
            return mac.doFinal();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Compares in constant time. */
    public static boolean verify(byte[] secret, String name, byte[] nonce, byte[] sessionHash, byte[] answer) {
        return answer != null && MessageDigest.isEqual(compute(secret, name, nonce, sessionHash), answer);
    }
}
