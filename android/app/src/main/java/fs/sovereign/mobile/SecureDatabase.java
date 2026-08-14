package fs.sovereign.mobile;

import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.security.keystore.UserNotAuthenticatedException;
import android.util.Base64;
import androidx.fragment.app.FragmentActivity;
import java.io.File;
import java.security.SecureRandom;
import java.util.function.Consumer;
import java.util.function.Function;
import javax.crypto.SecretKey;
import net.zetetic.database.sqlcipher.SQLiteDatabase;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * {@code secureStorage} capability (task 20.13, sovereign RFC 0093 §2) — the
 * real native backing for {@code @sovereignfs/bridge}'s per-plugin encrypted
 * key-value store: a single SQLCipher database file, keyed by a random
 * 256-bit key generated on-device, exactly as RFC 0093 §2 specifies.
 *
 * This supersedes {@code SecureStorage.java}'s original design of ciphertext
 * blobs in {@link SharedPreferences}. RFC 0093 §1 names {@code
 * @capacitor-community/sqlite} as the intended engine, but that plugin is
 * unusable as designed here: its entire API is JS-facing ({@code
 * window.Capacitor}), and this shell strips Capacitor's bridge from the
 * WebView whenever it shows remote content — see {@code
 * MainViewController.swift}'s "Bridge isolation" doc comment (the same is
 * true on Android; there is no separate Android-side doc for it because the
 * bridge stripping is iOS-specific WKWebView plumbing, but the resulting
 * unreachability of Capacitor's JS bridge from the remote page holds on both
 * platforms). Instead this links {@code net.zetetic:sqlcipher-android}, the
 * same native SQLCipher library that plugin itself depends on for Android,
 * directly, bypassing the plugin wrapper entirely.
 *
 * A genuine, Android-specific problem this file has to solve that iOS's
 * {@code SecureDatabase.swift} does not: Android Keystore keys are, by
 * design, never extractable — there is no Keystore equivalent of Keychain's
 * {@code SecItemCopyMatching}/{@code kSecReturnData} that hands back raw key
 * bytes. So the database's own 256-bit key cannot be *held* in Keystore the
 * way RFC 0093 §2 literally describes for iOS; instead it is generated with
 * {@link SecureRandom}, and Keystore holds a *wrapping* key (reusing {@code
 * SecureStorage.java}'s own {@code getOrCreateKey}/{@code encrypt}/{@code
 * decrypt} envelope, under its own dedicated alias) that encrypts the
 * database key for storage in a dedicated {@link SharedPreferences} file.
 * Unwrapping it still requires a live biometric/device-credential prompt
 * (Keystore's authentication-gated {@code Cipher.init()}), so the actual
 * security property RFC 0093 §2 asks for — release of the database key is
 * gated by presence — holds exactly the same; only the storage mechanics
 * for the key material itself necessarily differ from iOS.
 *
 * Matching {@code SecureStorage.java}'s own documented behavior (see its
 * class doc comment), both wrapping the database key on first generation
 * and unwrapping it on every later use go through {@code Cipher.init()} on
 * an authentication-gated Keystore key, so — unlike iOS, where key
 * generation itself is unprompted — even the very first use here prompts.
 *
 * Once open, the connection is cached and reused — {@link #withDatabase}
 * only re-prompts and reopens once {@code SecureStorage.VALIDITY_SECONDS}
 * (300s) has elapsed since the cached connection was opened, tracked by
 * wall-clock time against {@link #sharedDatabaseOpenedAtMillis}. This is
 * the Android analog of {@code SecureDatabase.swift}'s own reuse check
 * (there, comparing {@code LAContext} identity; here, comparing elapsed
 * time against the same constant) — both give this file the same real
 * re-lock window iOS gets, rather than either prompting on literally every
 * call or never re-prompting at all for the life of the process.
 */
final class SecureDatabase {

    private static final String DB_KEY_ALIAS = "fs.sovereign.mobile.secure-database-key";
    private static final String DB_KEY_PREFS_FILE = "sovereign_secure_database";
    private static final String DB_KEY_PREF_NAME = "database-encryption-key";
    private static final String DATABASE_FILE_NAME = "sovereign-secure.db";
    private static final int DB_KEY_LENGTH_BYTES = 32;

    private static final Object lock = new Object();
    private static SQLiteDatabase sharedDatabase;
    private static long sharedDatabaseOpenedAtMillis;

    private SecureDatabase() {}

    static void handle(FragmentActivity activity, JSONObject payload, Consumer<JSONObject> completion) {
        String op = payload.optString("op", null);
        String pluginId = payload.optString("pluginId", null);
        if (op == null || pluginId == null) {
            completion.accept(SecureStorage.failed("missing required \"op\" or \"pluginId\" field"));
            return;
        }

        switch (op) {
            case "get":
                String getKey = payload.optString("key", null);
                if (getKey == null) {
                    completion.accept(SecureStorage.failed("missing required \"key\" field"));
                    return;
                }
                withDatabase(activity, completion, db -> get(db, pluginId, getKey));
                break;
            case "set":
                String setKey = payload.optString("key", null);
                if (setKey == null) {
                    completion.accept(SecureStorage.failed("missing required \"key\" field"));
                    return;
                }
                withDatabase(activity, completion, db -> set(db, pluginId, setKey, payload.opt("value")));
                break;
            case "remove":
                String removeKey = payload.optString("key", null);
                if (removeKey == null) {
                    completion.accept(SecureStorage.failed("missing required \"key\" field"));
                    return;
                }
                withDatabase(activity, completion, db -> remove(db, pluginId, removeKey));
                break;
            case "keys":
                withDatabase(activity, completion, db -> listKeys(db, pluginId));
                break;
            case "clear":
                withDatabase(activity, completion, db -> clear(db, pluginId));
                break;
            default:
                completion.accept(SecureStorage.failed("unknown op \"" + op + "\""));
        }
    }

    /**
     * Every operation — including {@code remove}/{@code keys}/{@code
     * clear}, which {@code SecureStorage.java} does not gate — needs the
     * database open and therefore needs the wrapped database key, unlike
     * per-item Keystore/SharedPreferences entries where deleting or
     * enumerating by attribute never touches ciphertext. There is no
     * operation on a SQLCipher-encrypted file that can skip decryption; the
     * whole file, including its B-tree index pages, is unreadable without
     * the key. This still satisfies RFC 0093 §2's actual requirement
     * (release/use of the key is gated) — it is a difference in *how much*
     * each op needs the key, not whether the gate holds.
     */
    private static void withDatabase(
        FragmentActivity activity,
        Consumer<JSONObject> completion,
        Function<SQLiteDatabase, JSONObject> operation
    ) {
        if (!SecureStorage.canUseDeviceAuth(activity)) {
            completion.accept(SecureStorage.unavailable("secureStorage"));
            return;
        }
        synchronized (lock) {
            if (isSessionValidLocked()) {
                completion.accept(operation.apply(sharedDatabase));
                return;
            }
            closeSharedDatabaseLocked();
        }
        SecureStorage.promptThenRun(
            activity,
            completion,
            () -> {
                synchronized (lock) {
                    try {
                        if (!isSessionValidLocked()) {
                            sharedDatabase = openDatabase(activity);
                            sharedDatabaseOpenedAtMillis = System.currentTimeMillis();
                        }
                        completion.accept(operation.apply(sharedDatabase));
                    } catch (UserNotAuthenticatedException e) {
                        completion.accept(SecureStorage.dismissed());
                    } catch (Exception e) {
                        completion.accept(SecureStorage.failed("database operation failed: " + e.getMessage()));
                    }
                }
            }
        );
    }

    /** Callers must hold {@link #lock}. */
    private static boolean isSessionValidLocked() {
        return (
            sharedDatabase != null &&
            sharedDatabase.isOpen() &&
            System.currentTimeMillis() - sharedDatabaseOpenedAtMillis < SecureStorage.VALIDITY_SECONDS * 1000L
        );
    }

    /** Callers must hold {@link #lock}. */
    private static void closeSharedDatabaseLocked() {
        if (sharedDatabase != null) {
            sharedDatabase.close();
            sharedDatabase = null;
        }
    }

    /**
     * Closes the cached connection so the next call re-derives the
     * database key (and thus re-prompts). Not yet called from anywhere —
     * see {@code SecureStorage.swift}'s {@code invalidateSession()} for the
     * identical note; a real re-lock-on-background hook should call both
     * platforms' equivalents together.
     */
    static void invalidateSession() {
        synchronized (lock) {
            closeSharedDatabaseLocked();
        }
    }

    /**
     * Opens (creating if needed) the SQLCipher database using the raw
     * {@code byte[]} key overload of {@link
     * SQLiteDatabase#openOrCreateDatabase} — this applies the key directly
     * (no PBKDF2 passphrase stretching), matching the raw-key intent RFC
     * 0093 §2 describes and iOS's own hex-literal {@code PRAGMA key}
     * approach; stretching an already-256-bit {@link SecureRandom} value as
     * if it were a low-entropy human passphrase would add nothing but
     * latency.
     *
     * The file lives under {@link Context#getNoBackupFilesDir()}, not
     * {@code getFilesDir()} — this app has {@code android:allowBackup} on
     * with no exclusion rules, so anything under the ordinary files dir is
     * eligible for Android's Auto Backup. The database is fully encrypted
     * regardless (a backed-up copy would be inert without the
     * Keystore-wrapped key, which never leaves this device's secure
     * hardware), but RFC 0093's device-only tier promises no copy anywhere
     * else, full stop — this directory is the OS-provided way to guarantee
     * that without touching the app's global backup configuration.
     */
    private static SQLiteDatabase openDatabase(FragmentActivity activity) throws Exception {
        byte[] key = getOrCreateDatabaseKey(activity.getApplicationContext());
        File dbFile = new File(activity.getApplicationContext().getNoBackupFilesDir(), DATABASE_FILE_NAME);
        SQLiteDatabase db = SQLiteDatabase.openOrCreateDatabase(dbFile, key, null, null);
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS kv ("
                + "plugin_id TEXT NOT NULL, "
                + "key TEXT NOT NULL, "
                + "value TEXT NOT NULL, "
                + "PRIMARY KEY (plugin_id, key));"
        );
        return db;
    }

    /**
     * Reads the existing (Keystore-wrapped) database key, or generates and
     * stores one on first use. Both paths run a {@code Cipher} operation
     * against the authentication-gated Keystore wrapping key, so — unlike
     * iOS — even first-time generation here requires the live prompt this
     * method is always called from within (see {@link #withDatabase}).
     */
    private static byte[] getOrCreateDatabaseKey(Context context) throws Exception {
        SharedPreferences prefs = context.getSharedPreferences(DB_KEY_PREFS_FILE, Context.MODE_PRIVATE);
        SecretKey wrappingKey = SecureStorage.getOrCreateKey(DB_KEY_ALIAS);

        String stored = prefs.getString(DB_KEY_PREF_NAME, null);
        if (stored != null) {
            String decoded = SecureStorage.decrypt(wrappingKey, stored);
            return Base64.decode(decoded, Base64.NO_WRAP);
        }

        byte[] rawKey = new byte[DB_KEY_LENGTH_BYTES];
        new SecureRandom().nextBytes(rawKey);
        String encoded = Base64.encodeToString(rawKey, Base64.NO_WRAP);
        String encrypted = SecureStorage.encrypt(wrappingKey, encoded);
        prefs.edit().putString(DB_KEY_PREF_NAME, encrypted).apply();
        return rawKey;
    }

    /**
     * Values are stored wrapped as {@code {"v": <value>}}, matching {@code
     * SecureStorage.java}'s own {@code get}/{@code set} — {@code org.json}
     * can only parse an object or array root, not an arbitrary JSON
     * fragment (a bare string, number, boolean, or null), so every value
     * shape needs this envelope to round-trip correctly.
     */
    private static JSONObject get(SQLiteDatabase db, String pluginId, String key) {
        try (
            Cursor cursor = db.query(
                "kv",
                new String[] { "value" },
                "plugin_id = ? AND key = ?",
                new String[] { pluginId, key },
                null,
                null,
                null
            )
        ) {
            if (!cursor.moveToFirst()) {
                return SecureStorage.ok(JSONObject.NULL);
            }
            Object value = new JSONObject(cursor.getString(0)).get("v");
            return SecureStorage.ok(value);
        } catch (JSONException e) {
            return SecureStorage.failed("stored value could not be decoded");
        }
    }

    private static JSONObject set(SQLiteDatabase db, String pluginId, String key, Object value) {
        try {
            String json = new JSONObject().put("v", value == null ? JSONObject.NULL : value).toString();
            ContentValues values = new ContentValues();
            values.put("plugin_id", pluginId);
            values.put("key", key);
            values.put("value", json);
            db.insertWithOnConflict("kv", null, values, SQLiteDatabase.CONFLICT_REPLACE);
            return SecureStorage.ok(JSONObject.NULL);
        } catch (JSONException e) {
            return SecureStorage.failed("value could not be encoded");
        }
    }

    private static JSONObject remove(SQLiteDatabase db, String pluginId, String key) {
        db.delete("kv", "plugin_id = ? AND key = ?", new String[] { pluginId, key });
        return SecureStorage.ok(JSONObject.NULL);
    }

    private static JSONObject listKeys(SQLiteDatabase db, String pluginId) {
        JSONArray keys = new JSONArray();
        try (
            Cursor cursor = db.query("kv", new String[] { "key" }, "plugin_id = ?", new String[] { pluginId }, null, null, null)
        ) {
            while (cursor.moveToNext()) {
                keys.put(cursor.getString(0));
            }
        }
        return SecureStorage.ok(keys);
    }

    private static JSONObject clear(SQLiteDatabase db, String pluginId) {
        db.delete("kv", "plugin_id = ?", new String[] { pluginId });
        return SecureStorage.ok(JSONObject.NULL);
    }
}
