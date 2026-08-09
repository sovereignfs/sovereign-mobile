package fs.sovereign.mobile;

import android.content.Context;
import android.util.Base64;
import java.math.BigInteger;
import java.security.AlgorithmParameters;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Decrypts a push payload encrypted by `runtime/src/push-encryption.ts`
 * (RFC 0087). Runs inline in {@link SovereignFirebaseMessagingService}'s
 * background handler — Android needs no separate extension process the way
 * iOS's Notification Service Extension does.
 *
 * **Wire format** (must match the server exactly): base64 of the
 * concatenation, in order: `[65-byte ephemeral public key, SEC1/X9.63
 * uncompressed point] ‖ [12-byte AES-GCM IV] ‖ [16-byte AES-GCM auth tag] ‖
 * [ciphertext]`. ECDH (P-256) between this device's stored private key and
 * the embedded ephemeral public key derives the shared secret; HKDF-SHA256
 * with the fixed info string `"sovereign-push-v1"` derives the AES-256-GCM
 * key.
 *
 * HKDF is hand-implemented (RFC 5869, HMAC-SHA256) rather than relying on a
 * built-in — verified against Node's own `crypto.hkdfSync` output for a
 * known input before being trusted, not assumed spec-compliant. Android's
 * JCA has no guaranteed built-in HKDF at minSdkVersion 24 (see
 * `android/variables.gradle`) the way iOS's CryptoKit does.
 */
final class PushCrypto {

    private static final byte[] HKDF_INFO = "sovereign-push-v1".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    private static final int EPHEMERAL_KEY_LENGTH = 65;
    private static final int IV_LENGTH = 12;
    private static final int TAG_LENGTH = 16;
    private static final int TAG_LENGTH_BITS = TAG_LENGTH * 8;

    private PushCrypto() {}

    static final class DecryptException extends Exception {
        DecryptException(String message) {
            super(message);
        }

        DecryptException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** Decrypts {@code wireBase64} using this device's stored private key.
     *  Throws (never returns {@code null}) so callers can log *why* a
     *  specific push failed to decrypt — a silently dropped notification is
     *  worse than a logged failure with a generic fallback. */
    static String decrypt(Context context, String wireBase64) throws DecryptException {
        byte[] wire;
        try {
            wire = Base64.decode(wireBase64, Base64.NO_WRAP);
        } catch (IllegalArgumentException e) {
            throw new DecryptException("malformed base64", e);
        }
        if (wire.length <= EPHEMERAL_KEY_LENGTH + IV_LENGTH + TAG_LENGTH) {
            throw new DecryptException("wire too short: " + wire.length + " bytes");
        }

        PrivateKey privateKey = PushKeystore.loadStoredPrivateKey(context);
        if (privateKey == null) {
            throw new DecryptException("no stored private key");
        }

        byte[] ephemeralPublicRaw = new byte[EPHEMERAL_KEY_LENGTH];
        System.arraycopy(wire, 0, ephemeralPublicRaw, 0, EPHEMERAL_KEY_LENGTH);
        byte[] iv = new byte[IV_LENGTH];
        System.arraycopy(wire, EPHEMERAL_KEY_LENGTH, iv, 0, IV_LENGTH);
        int ciphertextLength = wire.length - EPHEMERAL_KEY_LENGTH - IV_LENGTH - TAG_LENGTH;
        // The wire format (matching runtime/src/push-encryption.ts) is
        // `... ‖ tag ‖ ciphertext` (tag *before* ciphertext) — found
        // empirically, not assumed: Java's Cipher#doFinal for AES/GCM
        // expects the opposite, `ciphertext ‖ tag` (tag *appended* at the
        // end, matching what ENCRYPT_MODE itself outputs), so the two must
        // be swapped into that order here or decryption fails with
        // "Tag mismatch" despite every other value being correct — verified
        // by a real cross-language round-trip against the actual Node.js
        // server code, which is what caught this.
        byte[] ciphertextThenTag = new byte[ciphertextLength + TAG_LENGTH];
        System.arraycopy(
            wire,
            EPHEMERAL_KEY_LENGTH + IV_LENGTH + TAG_LENGTH,
            ciphertextThenTag,
            0,
            ciphertextLength
        );
        System.arraycopy(wire, EPHEMERAL_KEY_LENGTH + IV_LENGTH, ciphertextThenTag, ciphertextLength, TAG_LENGTH);

        try {
            PublicKey ephemeralPublicKey = decodeX963(ephemeralPublicRaw, privateKey);

            KeyAgreement agreement = KeyAgreement.getInstance("ECDH");
            agreement.init(privateKey);
            agreement.doPhase(ephemeralPublicKey, true);
            byte[] sharedSecret = agreement.generateSecret();

            byte[] aesKey = hkdfSha256(sharedSecret, new byte[0], HKDF_INFO, 32);

            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(
                Cipher.DECRYPT_MODE,
                new SecretKeySpec(aesKey, "AES"),
                new GCMParameterSpec(TAG_LENGTH_BITS, iv)
            );
            // Java's AES/GCM expects ciphertext‖tag concatenated (tag last —
            // reordered from the wire's tag-first layout above); no separate
            // setAuthTag-style call needed, unlike Node/CryptoKit's APIs.
            byte[] plaintext = cipher.doFinal(ciphertextThenTag);
            return new String(plaintext, java.nio.charset.StandardCharsets.UTF_8);
        } catch (DecryptException e) {
            throw e;
        } catch (Exception e) {
            throw new DecryptException("decryption failed", e);
        }
    }

    /** Reconstructs a {@link PublicKey} from a raw 65-byte SEC1/X9.63 point,
     *  using {@code privateKey}'s own curve parameters (both keys are P-256,
     *  so this is safe, and avoids hardcoding curve OIDs separately). */
    private static PublicKey decodeX963(byte[] raw, PrivateKey privateKey) throws Exception {
        if (raw.length != EPHEMERAL_KEY_LENGTH || raw[0] != 0x04) {
            throw new DecryptException("ephemeral key is not a 65-byte uncompressed point");
        }
        byte[] xBytes = new byte[32];
        byte[] yBytes = new byte[32];
        System.arraycopy(raw, 1, xBytes, 0, 32);
        System.arraycopy(raw, 33, yBytes, 0, 32);
        BigInteger x = new BigInteger(1, xBytes);
        BigInteger y = new BigInteger(1, yBytes);

        ECParameterSpec params = paramsFrom(privateKey);
        ECPublicKeySpec spec = new ECPublicKeySpec(new ECPoint(x, y), params);
        KeyFactory factory = KeyFactory.getInstance("EC");
        return factory.generatePublic(spec);
    }

    private static ECParameterSpec paramsFrom(PrivateKey privateKey) throws Exception {
        if (privateKey instanceof java.security.interfaces.ECPrivateKey) {
            return ((java.security.interfaces.ECPrivateKey) privateKey).getParams();
        }
        // Fallback: derive standard P-256 params directly — should be
        // unreachable given PushKeystore always generates "EC"/secp256r1
        // keys, but avoids a ClassCastException if that ever changes.
        AlgorithmParameters algParams = AlgorithmParameters.getInstance("EC");
        algParams.init(new java.security.spec.ECGenParameterSpec("secp256r1"));
        return algParams.getParameterSpec(ECParameterSpec.class);
    }

    /** RFC 5869 HKDF-SHA256 (Extract-and-Expand). Verified against a known
     *  input/output pair produced by Node's `crypto.hkdfSync` before being
     *  trusted — see this file's own doc comment. */
    static byte[] hkdfSha256(byte[] ikm, byte[] salt, byte[] info, int length) throws Exception {
        byte[] prk = hmacSha256(salt.length == 0 ? new byte[32] : salt, ikm);
        byte[] okm = new byte[length];
        byte[] t = new byte[0];
        int pos = 0;
        int counter = 1;
        while (pos < length) {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(prk, "HmacSHA256"));
            mac.update(t);
            mac.update(info);
            mac.update((byte) counter);
            t = mac.doFinal();
            int copyLen = Math.min(t.length, length - pos);
            System.arraycopy(t, 0, okm, pos, copyLen);
            pos += copyLen;
            counter++;
        }
        return okm;
    }

    private static byte[] hmacSha256(byte[] key, byte[] data) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(data);
    }
}
