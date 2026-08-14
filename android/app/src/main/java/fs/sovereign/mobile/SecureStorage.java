package fs.sovereign.mobile;

import android.app.KeyguardManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.security.keystore.UserNotAuthenticatedException;
import android.util.Base64;
import androidx.biometric.BiometricManager;
import androidx.biometric.BiometricPrompt;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.FragmentActivity;
import java.security.KeyStore;
import java.util.function.Consumer;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * {@code secureStorage} capability (task 20.13, sovereign RFC 0093 §2) — the
 * Capacitor transport of {@code @sovereignfs/bridge}'s per-plugin encrypted
 * key-value store, gated behind a live biometric-or-device-passcode prompt.
 *
 * Unlike iOS's Keychain (see {@code SecureStorage.swift}), the Android
 * Keystore has no per-item access-control primitive for arbitrary data —
 * only cryptographic keys carry {@code setUserAuthenticationRequired}. So
 * this stores one authentication-gated AES-256-GCM key in the Keystore, and
 * plain (already-ciphertext) blobs in ordinary {@link SharedPreferences}
 * keyed by {@code pluginId::key} — the same shape {@code PushKeystore.java}
 * uses for the push encryption private key, except that key is intentionally
 * <strong>not</strong> authentication-gated (silent background delivery),
 * where this one always is.
 *
 * A genuine platform asymmetry from iOS, stated here rather than glossed
 * over: a Keystore key with {@code setUserAuthenticationRequired(true)}
 * requires a valid authentication window for <strong>both</strong>
 * encryption and decryption — {@code Cipher.init()} throws {@link
 * UserNotAuthenticatedException} for either direction outside the window.
 * iOS Keychain access control gates reads only (see that file's doc
 * comment for why writes don't prompt there). So on Android, {@code set}
 * prompts just like {@code get}; on iOS it does not. Both still satisfy RFC
 * 0093 §2's actual requirement — release/use of the key is gated — this is
 * a difference in *when* the platform enforces it, not whether it does.
 *
 * {@code .userPresence}'s Android equivalent is
 * {@code AUTH_BIOMETRIC_STRONG | AUTH_DEVICE_CREDENTIAL} (API 30+) or a
 * positive {@code setUserAuthenticationValidityDurationSeconds} (below
 * that, which — unlike the {@code -1} biometric-only sentinel — already
 * accepts the lock-screen credential too). Deliberately never
 * biometric-only, matching RFC 0093 §5's explicit rejection of that
 * default. A {@link BiometricPrompt.CryptoObject} bound directly to the
 * cipher is <strong>not</strong> used here: Android does not allow
 * combining {@code CryptoObject} with a device-credential-allowed prompt
 * (undocumented until you hit it — the platform silently expects the
 * fallback prompt path instead). The key's own authentication-validity
 * window is what enforces the gate instead; the prompt and the cipher
 * operation are correlated by that window, not by a shared object.
 */
final class SecureStorage {

    private static final String KEY_ALIAS = "fs.sovereign.mobile.secure-storage-key";
    private static final String KEYSTORE_PROVIDER = "AndroidKeyStore";
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final String PREFS_FILE = "sovereign_secure_storage";
    private static final int GCM_IV_LENGTH_BYTES = 12;
    private static final int GCM_TAG_LENGTH_BITS = 128;

    /**
     * How long a successful prompt keeps the Keystore key usable before the
     * next operation prompts again — matches {@code
     * packages/sdk/src/device-only-storage.ts}'s {@code
     * DEFAULT_RE_LOCK_POLICY} ('5m') in the {@code sovereign} monorepo, and
     * iOS's own {@code reuseWindow} constant. Fixed for now; wiring the
     * user's actual, adjustable re-lock preference through to this constant
     * (which Android's Keystore bakes in at key-*generation* time, not
     * per-operation) is deferred — see epic task 1.22's re-lock-enforcement
     * follow-up.
     *
     * Package-private, not {@code private} — {@code SecureDatabase.java}
     * tracks its own cached connection's age against this exact window, so
     * the database and this file's own per-value Keystore key share one
     * definition of "how long is a session valid" rather than each hard
     * -coding an independent copy of {@code 300}.
     */
    static final int VALIDITY_SECONDS = 300;

    private SecureStorage() {}

    static void handle(FragmentActivity activity, JSONObject payload, Consumer<JSONObject> completion) {
        String op = payload.optString("op", null);
        String pluginId = payload.optString("pluginId", null);
        if (op == null || pluginId == null) {
            completion.accept(failed("missing required \"op\" or \"pluginId\" field"));
            return;
        }

        switch (op) {
            case "get":
                String getKey = payload.optString("key", null);
                if (getKey == null) {
                    completion.accept(failed("missing required \"key\" field"));
                    return;
                }
                get(activity, pluginId, getKey, completion);
                break;
            case "set":
                String setKey = payload.optString("key", null);
                if (setKey == null) {
                    completion.accept(failed("missing required \"key\" field"));
                    return;
                }
                set(activity, pluginId, setKey, payload.opt("value"), completion);
                break;
            case "remove":
                String removeKey = payload.optString("key", null);
                if (removeKey == null) {
                    completion.accept(failed("missing required \"key\" field"));
                    return;
                }
                remove(activity, pluginId, removeKey, completion);
                break;
            case "keys":
                listKeys(activity, pluginId, completion);
                break;
            case "clear":
                clear(activity, pluginId, completion);
                break;
            default:
                completion.accept(failed("unknown op \"" + op + "\""));
        }
    }

    /**
     * Whether this device can satisfy the authentication requirement at
     * all right now — no biometric enrolled and no lock-screen credential
     * set means the OS can never grant the validity window, matching
     * sovereign RFC 0093 §5 / epic task 1.22's no-device-passcode
     * hard-block case.
     *
     * Package-private, not {@code private} — {@code SecureDatabase.java}
     * runs the identical check before touching its own Keystore-wrapped
     * database key.
     */
    static boolean canUseDeviceAuth(Context context) {
        BiometricManager manager = BiometricManager.from(context);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            int authenticators =
                BiometricManager.Authenticators.BIOMETRIC_STRONG | BiometricManager.Authenticators.DEVICE_CREDENTIAL;
            return manager.canAuthenticate(authenticators) == BiometricManager.BIOMETRIC_SUCCESS;
        }
        // Pre-R BiometricManager has no combined-authenticator query; a
        // positive setUserAuthenticationValidityDurationSeconds (below)
        // already accepts the lock-screen credential on these API levels,
        // so check that directly rather than biometric enrollment alone.
        KeyguardManager keyguardManager = (KeyguardManager) context.getSystemService(Context.KEYGUARD_SERVICE);
        return keyguardManager != null && keyguardManager.isDeviceSecure();
    }

    /**
     * Package-private and parameterized by {@code alias}, not {@code
     * private}/hardcoded to {@link #KEY_ALIAS} — {@code SecureDatabase.java}
     * generates the identical key shape under its own, separate alias to
     * wrap its database key, keeping the two Keystore entries independent.
     */
    static SecretKey getOrCreateKey(String alias) throws Exception {
        KeyStore keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER);
        keyStore.load(null);
        if (keyStore.containsAlias(alias)) {
            return (SecretKey) keyStore.getKey(alias, null);
        }

        KeyGenParameterSpec.Builder specBuilder = new KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setUserAuthenticationRequired(true);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            specBuilder.setUserAuthenticationParameters(
                VALIDITY_SECONDS,
                KeyProperties.AUTH_BIOMETRIC_STRONG | KeyProperties.AUTH_DEVICE_CREDENTIAL
            );
        } else {
            // A positive duration here (unlike the -1 sentinel) already
            // accepts the lock-screen credential, not biometric alone.
            specBuilder.setUserAuthenticationValidityDurationSeconds(VALIDITY_SECONDS);
        }

        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER);
        generator.init(specBuilder.build());
        return generator.generateKey();
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE);
    }

    private static String storageKey(String pluginId, String key) {
        return pluginId + "::" + key;
    }

    /**
     * Shows the biometric-or-device-credential prompt (no {@link
     * BiometricPrompt.CryptoObject} — see the class doc comment), then runs
     * {@code onSuccess} once it succeeds. {@code onSuccess} is responsible
     * for actually using the Keystore key and must itself call {@code
     * completion} exactly once.
     *
     * Package-private, not {@code private} — {@code SecureDatabase.java}
     * shows the identical prompt before touching its own Keystore-wrapped
     * database key.
     */
    static void promptThenRun(FragmentActivity activity, Consumer<JSONObject> completion, Runnable onSuccess) {
        BiometricPrompt.PromptInfo.Builder promptBuilder = new BiometricPrompt.PromptInfo.Builder()
            .setTitle("Unlock secure storage");
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            promptBuilder.setAllowedAuthenticators(
                BiometricManager.Authenticators.BIOMETRIC_STRONG | BiometricManager.Authenticators.DEVICE_CREDENTIAL
            );
        } else {
            // setNegativeButtonText() is mutually exclusive with device
            // credential being allowed on either API path — never set it
            // alongside this branch or the one above.
            promptBuilder.setDeviceCredentialAllowed(true);
        }
        BiometricPrompt.PromptInfo promptInfo = promptBuilder.build();

        BiometricPrompt prompt = new BiometricPrompt(
            activity,
            ContextCompat.getMainExecutor(activity),
            new BiometricPrompt.AuthenticationCallback() {
                @Override
                public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult result) {
                    onSuccess.run();
                }

                @Override
                public void onAuthenticationError(int errorCode, CharSequence errString) {
                    switch (errorCode) {
                        case BiometricPrompt.ERROR_USER_CANCELED:
                        case BiometricPrompt.ERROR_NEGATIVE_BUTTON:
                        case BiometricPrompt.ERROR_CANCELED:
                            completion.accept(dismissed());
                            break;
                        case BiometricPrompt.ERROR_LOCKOUT:
                        case BiometricPrompt.ERROR_LOCKOUT_PERMANENT:
                        case BiometricPrompt.ERROR_NO_BIOMETRICS:
                        case BiometricPrompt.ERROR_NO_DEVICE_CREDENTIAL:
                        case BiometricPrompt.ERROR_HW_NOT_PRESENT:
                        case BiometricPrompt.ERROR_HW_UNAVAILABLE:
                            completion.accept(unavailable("secureStorage"));
                            break;
                        default:
                            completion.accept(
                                failed(errString != null ? errString.toString() : "authentication error")
                            );
                    }
                }
            }
        );

        prompt.authenticate(promptInfo);
    }

    private static void get(FragmentActivity activity, String pluginId, String key, Consumer<JSONObject> completion) {
        if (!canUseDeviceAuth(activity)) {
            completion.accept(unavailable("secureStorage"));
            return;
        }
        String stored = prefs(activity).getString(storageKey(pluginId, key), null);
        if (stored == null) {
            completion.accept(ok(JSONObject.NULL));
            return;
        }
        promptThenRun(
            activity,
            completion,
            () -> {
                try {
                    Object value = new JSONObject(decrypt(getOrCreateKey(KEY_ALIAS), stored)).get("v");
                    completion.accept(ok(value));
                } catch (UserNotAuthenticatedException e) {
                    completion.accept(dismissed());
                } catch (Exception e) {
                    completion.accept(failed("Keystore read failed: " + e.getMessage()));
                }
            }
        );
    }

    private static void set(
        FragmentActivity activity,
        String pluginId,
        String key,
        Object value,
        Consumer<JSONObject> completion
    ) {
        if (!canUseDeviceAuth(activity)) {
            completion.accept(unavailable("secureStorage"));
            return;
        }
        promptThenRun(
            activity,
            completion,
            () -> {
                try {
                    String plaintext = new JSONObject().put("v", value == null ? JSONObject.NULL : value).toString();
                    String encrypted = encrypt(getOrCreateKey(KEY_ALIAS), plaintext);
                    prefs(activity).edit().putString(storageKey(pluginId, key), encrypted).apply();
                    completion.accept(ok(JSONObject.NULL));
                } catch (UserNotAuthenticatedException e) {
                    completion.accept(dismissed());
                } catch (Exception e) {
                    completion.accept(failed("Keystore write failed: " + e.getMessage()));
                }
            }
        );
    }

    private static void remove(FragmentActivity activity, String pluginId, String key, Consumer<JSONObject> completion) {
        prefs(activity).edit().remove(storageKey(pluginId, key)).apply();
        completion.accept(ok(JSONObject.NULL));
    }

    /** Enumerating stored key names reads no ciphertext, so this never prompts. */
    private static void listKeys(Context context, String pluginId, Consumer<JSONObject> completion) {
        String prefix = pluginId + "::";
        JSONArray keys = new JSONArray();
        for (String storedKey : prefs(context).getAll().keySet()) {
            if (storedKey.startsWith(prefix)) {
                keys.put(storedKey.substring(prefix.length()));
            }
        }
        completion.accept(ok(keys));
    }

    private static void clear(Context context, String pluginId, Consumer<JSONObject> completion) {
        String prefix = pluginId + "::";
        SharedPreferences.Editor editor = prefs(context).edit();
        for (String storedKey : prefs(context).getAll().keySet()) {
            if (storedKey.startsWith(prefix)) {
                editor.remove(storedKey);
            }
        }
        editor.apply();
        completion.accept(ok(JSONObject.NULL));
    }

    /**
     * Package-private, not {@code private} — {@code SecureDatabase.java}
     * reuses this to wrap/unwrap its own database key under its own
     * Keystore alias, rather than duplicating the IV-prefixed AES-GCM
     * envelope shape.
     */
    static String encrypt(SecretKey key, String plaintext) throws Exception {
        Cipher cipher = Cipher.getInstance(TRANSFORMATION);
        cipher.init(Cipher.ENCRYPT_MODE, key);
        byte[] iv = cipher.getIV();
        byte[] ciphertext = cipher.doFinal(plaintext.getBytes("UTF-8"));
        byte[] combined = new byte[iv.length + ciphertext.length];
        System.arraycopy(iv, 0, combined, 0, iv.length);
        System.arraycopy(ciphertext, 0, combined, iv.length, ciphertext.length);
        return Base64.encodeToString(combined, Base64.NO_WRAP);
    }

    static String decrypt(SecretKey key, String stored) throws Exception {
        byte[] combined = Base64.decode(stored, Base64.NO_WRAP);
        byte[] iv = new byte[GCM_IV_LENGTH_BYTES];
        System.arraycopy(combined, 0, iv, 0, GCM_IV_LENGTH_BYTES);
        byte[] ciphertext = new byte[combined.length - GCM_IV_LENGTH_BYTES];
        System.arraycopy(combined, GCM_IV_LENGTH_BYTES, ciphertext, 0, ciphertext.length);
        Cipher cipher = Cipher.getInstance(TRANSFORMATION);
        cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv));
        byte[] plaintext = cipher.doFinal(ciphertext);
        return new String(plaintext, "UTF-8");
    }

    /** Package-private — {@code SecureDatabase.java} builds identically-shaped responses. */
    static JSONObject ok(Object value) {
        try {
            return new JSONObject().put("status", "ok").put("value", value);
        } catch (JSONException e) {
            throw new RuntimeException(e);
        }
    }

    static JSONObject unavailable(String capability) {
        try {
            return new JSONObject().put("status", "unavailable").put("capability", capability);
        } catch (JSONException e) {
            throw new RuntimeException(e);
        }
    }

    static JSONObject dismissed() {
        try {
            return new JSONObject().put("status", "dismissed");
        } catch (JSONException e) {
            throw new RuntimeException(e);
        }
    }

    static JSONObject failed(String error) {
        try {
            return new JSONObject().put("status", "failed").put("error", error);
        } catch (JSONException e) {
            throw new RuntimeException(e);
        }
    }
}
