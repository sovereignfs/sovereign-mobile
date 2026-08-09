package fs.sovereign.mobile;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.util.Log;
import android.webkit.CookieManager;
import androidx.activity.result.ActivityResultLauncher;
import androidx.core.content.ContextCompat;
import com.google.firebase.messaging.FirebaseMessaging;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import org.json.JSONObject;

/**
 * Native mobile push registration (RFC 0087, workstream 0005 leg 4) —
 * Android counterpart to iOS's {@code PushRegistration.swift}. See that
 * file's doc comment for why this is deliberately entirely native, with no
 * new {@code sovereignBridge} capability: the same reasoning (no isolation
 * between shell and plugin JS on this WebView; {@code AGENTS.md}'s "new
 * device capability needs an RFC 0083 registry entry first" rule) applies
 * identically here.
 *
 * A stale token self-heals rather than being actively revoked on sign-out —
 * see the iOS file's "Known gap" note, which applies equally on this
 * platform.
 */
final class PushRegistration {

    private static final String TAG = "PushRegistration";
    private static final String LAST_REGISTERED_URL_PREF = "sovereign.push.lastRegisteredUrl";
    private static final String PREFS_FILE = "sovereign_push_registration";

    private PushRegistration() {}

    /** Call from {@code MainActivity#onResume}. Idempotent and cheap on
     *  every call unless there's actually a new instance to register with. */
    static void attemptRegistrationIfNeeded(Activity activity, ActivityResultLauncher<String> permissionLauncher) {
        String activeUrl = activeInstanceUrl(activity);
        if (activeUrl == null) return;

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            boolean granted =
                ContextCompat.checkSelfPermission(activity, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED;
            if (!granted) {
                MainActivity.setPendingNotificationPermissionCallback(result -> {
                    if (Boolean.TRUE.equals(result)) {
                        registerIfNewInstance(activity, activeUrl);
                    }
                });
                permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS);
                return;
            }
        }
        registerIfNewInstance(activity, activeUrl);
    }

    private static void registerIfNewInstance(Context context, String activeUrl) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE);
        if (activeUrl.equals(prefs.getString(LAST_REGISTERED_URL_PREF, null))) {
            return; // Already registered for this instance — re-registering is harmless but pointless.
        }

        String publicKey = PushKeystore.getOrCreatePublicKeyBase64(context);
        if (publicKey == null) {
            Log.w(TAG, "failed to generate/load the encryption keypair — aborting registration");
            return;
        }

        FirebaseMessaging.getInstance()
            .getToken()
            .addOnSuccessListener(deviceToken -> register(context, activeUrl, deviceToken, publicKey))
            .addOnFailureListener(e -> Log.w(TAG, "FCM token fetch failed", e));
    }

    private static void register(Context context, String activeUrl, String deviceToken, String publicKey) {
        String cookieHeader = CookieManager.getInstance().getCookie(activeUrl);
        if (cookieHeader == null || cookieHeader.isEmpty()) {
            Log.i(TAG, "no session cookie for " + activeUrl + " — user is not signed in yet");
            return;
        }

        new Thread(() -> {
            try {
                URL url = new URL(activeUrl + "/api/account/push-device-token");
                HttpURLConnection conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("POST");
                conn.setRequestProperty("Content-Type", "application/json");
                conn.setRequestProperty("Cookie", cookieHeader);
                conn.setDoOutput(true);

                JSONObject body = new JSONObject();
                body.put("platform", "android");
                body.put("deviceToken", deviceToken);
                body.put("publicKey", publicKey);

                try (OutputStream os = conn.getOutputStream()) {
                    os.write(body.toString().getBytes(StandardCharsets.UTF_8));
                }

                int status = conn.getResponseCode();
                if (status >= 200 && status < 300) {
                    context
                        .getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)
                        .edit()
                        .putString(LAST_REGISTERED_URL_PREF, activeUrl)
                        .apply();
                    Log.i(TAG, "registered device token with " + url.getHost());
                } else {
                    Log.w(TAG, "registration rejected with status " + status);
                }
                conn.disconnect();
            } catch (Exception e) {
                Log.w(TAG, "registration request failed", e);
            }
        })
            .start();
    }

    /** Reads the same {@code sovereign.activeUrl} value {@code src/store.ts}
     *  writes via {@code @capacitor/preferences} — that plugin stores
     *  directly in a {@code "CapacitorStorage"} SharedPreferences file
     *  (verified against {@code @capacitor/preferences}'s actual Android
     *  source, not assumed), so this reads it with no IPC or JS round-trip
     *  needed. */
    private static String activeInstanceUrl(Context context) {
        return context.getSharedPreferences("CapacitorStorage", Context.MODE_PRIVATE).getString("sovereign.activeUrl", null);
    }

    /** Called by {@link SovereignFirebaseMessagingService} when FCM issues a
     *  new/rotated token — re-registers with whatever instance is currently
     *  active, if any, mirroring the initial-registration path above. */
    static void handleTokenRefresh(Context context, String newToken) {
        String activeUrl = activeInstanceUrl(context);
        if (activeUrl == null) return;
        String publicKey = PushKeystore.getOrCreatePublicKeyBase64(context);
        if (publicKey == null) return;
        register(context, activeUrl, newToken, publicKey);
    }
}
