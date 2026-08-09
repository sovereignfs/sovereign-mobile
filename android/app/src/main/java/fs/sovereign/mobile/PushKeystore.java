package fs.sovereign.mobile;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;
import androidx.security.crypto.EncryptedSharedPreferences;
import androidx.security.crypto.MasterKey;
import java.math.BigInteger;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.PKCS8EncodedKeySpec;

/**
 * Push encryption keypair storage (RFC 0087, workstream 0005 leg 4).
 *
 * minSdkVersion 24 (see android/variables.gradle) predates API 31's
 * Keystore-native EC key-agreement support ({@code PURPOSE_AGREE_KEY}), so
 * this cannot use a hardware-backed Keystore EC key directly for ECDH the
 * way {@code biometrics.confirm}/{@code notifications.native} lean on
 * platform APIs elsewhere in this codebase. Instead: a software P-256
 * keypair (standard JCA {@code KeyPairGenerator}), with the private key's
 * PKCS#8 bytes stored in {@link EncryptedSharedPreferences} — AES-256-GCM at
 * rest, keyed by a Keystore-resident master key ({@link MasterKey}) that
 * never itself leaves the Keystore. This is the standard, broadly-compatible
 * Android pattern for "store a secret at rest, protected by the OS
 * Keystore" and mirrors iOS's `PushKeychain.swift` (also a software key,
 * Keychain-protected rather than Secure-Enclave-backed, for the same
 * simplicity/compatibility reasons).
 *
 * The matching public key is stored alongside the private key **at
 * generation time**, not re-derived from the private key on later reads —
 * Java's generic {@link PrivateKey} interface exposes no portable way to
 * recompute the public point from just the private scalar without either an
 * `ECPrivateKey`-specific curve-multiplication routine or a provider-
 * specific API. Storing the already-known public key once is simpler and
 * has no downside (it is not secret).
 */
final class PushKeystore {

    private static final String PREFS_FILE = "sovereign_push_keystore";
    private static final String PRIVATE_KEY_PREF = "private_key_pkcs8";
    private static final String PUBLIC_KEY_PREF = "public_key_x963";
    private static final String EC_CURVE = "secp256r1"; // P-256
    private static final int COORDINATE_LENGTH = 32; // P-256 field element size

    private PushKeystore() {}

    private static SharedPreferences encryptedPrefs(Context context) throws Exception {
        MasterKey masterKey = new MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build();
        return EncryptedSharedPreferences.create(
            context,
            PREFS_FILE,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        );
    }

    /** Returns the base64 65-byte uncompressed SEC1/X9.63 public key point
     *  (`0x04 || X || Y`) — the exact format `runtime/src/push-encryption.ts`
     *  expects, matching iOS's `x963Representation` exactly (verified
     *  cross-language against the real server code — see
     *  `PushRegistration.swift`'s doc comment for that verification).
     *  Generates and stores a new keypair on first call; returns the
     *  existing one's public key on every call after. Returns {@code null}
     *  on any Keystore/crypto failure — callers must treat that as
     *  "registration not possible right now", not fatal. */
    static String getOrCreatePublicKeyBase64(Context context) {
        try {
            SharedPreferences prefs = encryptedPrefs(context);
            String existingPublicKey = prefs.getString(PUBLIC_KEY_PREF, null);
            if (existingPublicKey != null) {
                return existingPublicKey;
            }

            KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(new ECGenParameterSpec(EC_CURVE));
            KeyPair pair = generator.generateKeyPair();

            String publicKeyBase64 = encodeX963((ECPublicKey) pair.getPublic());
            String privateKeyBase64 = Base64.encodeToString(pair.getPrivate().getEncoded(), Base64.NO_WRAP);
            prefs
                .edit()
                .putString(PRIVATE_KEY_PREF, privateKeyBase64)
                .putString(PUBLIC_KEY_PREF, publicKeyBase64)
                .apply();

            return publicKeyBase64;
        } catch (Exception e) {
            return null;
        }
    }

    /** Loads the stored private key for decryption — used by
     *  {@link PushCrypto}. Returns {@code null} if none is stored yet or on
     *  any failure. */
    static PrivateKey loadStoredPrivateKey(Context context) {
        try {
            SharedPreferences prefs = encryptedPrefs(context);
            String pkcs8Base64 = prefs.getString(PRIVATE_KEY_PREF, null);
            if (pkcs8Base64 == null) return null;
            byte[] pkcs8 = Base64.decode(pkcs8Base64, Base64.NO_WRAP);
            KeyFactory factory = KeyFactory.getInstance("EC");
            return factory.generatePrivate(new PKCS8EncodedKeySpec(pkcs8));
        } catch (Exception e) {
            return null;
        }
    }

    /** `0x04 || X || Y`, each coordinate left-zero-padded to 32 bytes —
     *  {@link ECPoint#getAffineX()}/{@code getAffineY()} return a
     *  {@link BigInteger}, whose {@code toByteArray()} can be shorter than
     *  32 bytes (leading zero byte(s) stripped) or, rarely, 33 bytes (a
     *  leading `0x00` sign byte BigInteger adds when the high bit of a
     *  genuinely 32-byte value is set) — both must be normalized to exactly
     *  32, or the point encoding silently corrupts for a fraction of keys. */
    static String encodeX963(ECPublicKey publicKey) {
        ECPoint point = publicKey.getW();
        byte[] x = toFixedLength(point.getAffineX(), COORDINATE_LENGTH);
        byte[] y = toFixedLength(point.getAffineY(), COORDINATE_LENGTH);
        byte[] encoded = new byte[1 + COORDINATE_LENGTH * 2];
        encoded[0] = 0x04;
        System.arraycopy(x, 0, encoded, 1, COORDINATE_LENGTH);
        System.arraycopy(y, 0, encoded, 1 + COORDINATE_LENGTH, COORDINATE_LENGTH);
        return Base64.encodeToString(encoded, Base64.NO_WRAP);
    }

    private static byte[] toFixedLength(BigInteger value, int length) {
        byte[] raw = value.toByteArray();
        if (raw.length == length) return raw;
        byte[] fixed = new byte[length];
        if (raw.length > length) {
            // Strip a leading 0x00 sign byte BigInteger added.
            System.arraycopy(raw, raw.length - length, fixed, 0, length);
        } else {
            System.arraycopy(raw, 0, fixed, length - raw.length, raw.length);
        }
        return fixed;
    }
}
