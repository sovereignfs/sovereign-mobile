package fs.sovereign.mobile;

import android.app.NotificationManager;
import android.content.Context;
import android.os.Build;
import android.util.Log;
import androidx.core.app.NotificationChannelCompat;
import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;
import com.google.firebase.messaging.FirebaseMessagingService;
import com.google.firebase.messaging.RemoteMessage;
import java.util.Map;
import org.json.JSONObject;

/**
 * Android's push receive path (RFC 0087, workstream 0005 leg 4) — decrypts
 * inline in this background handler, no separate extension/process needed
 * the way iOS requires a Notification Service Extension (Android's FCM data
 * messages already deliver to app code before any notification is shown,
 * unlike APNs' OS-composed banners).
 *
 * {@code apps/relay/src/fcm.ts} sends a **data-only** message (no
 * {@code notification} block) specifically so this method is always
 * invoked, in foreground and background alike — an FCM notification-block
 * message would let the OS auto-display the (encrypted, meaningless)
 * content directly when the app is backgrounded, bypassing this decrypt
 * step entirely.
 */
public class SovereignFirebaseMessagingService extends FirebaseMessagingService {

    private static final String TAG = "SovereignFCM";
    /** Must match `BridgeCapabilities.NOTIFICATION_CHANNEL_ID` — same
     *  channel `notifications.native` (RFC 0083) already creates/uses, so
     *  native pushes and local `notifications.native` calls share one
     *  user-visible channel rather than fragmenting notification settings. */
    private static final String NOTIFICATION_CHANNEL_ID = "sovereign-bridge";

    @Override
    public void onNewToken(String token) {
        PushRegistration.handleTokenRefresh(getApplicationContext(), token);
    }

    @Override
    public void onMessageReceived(RemoteMessage remoteMessage) {
        Map<String, String> data = remoteMessage.getData();
        String encryptedPayload = data.get("encryptedPayload");
        if (encryptedPayload == null) {
            Log.w(TAG, "received a push with no encryptedPayload — ignoring");
            return;
        }

        String decryptedJson;
        try {
            decryptedJson = PushCrypto.decrypt(getApplicationContext(), encryptedPayload);
        } catch (PushCrypto.DecryptException e) {
            Log.w(TAG, "decrypt failed", e);
            return;
        }

        String title;
        String body;
        try {
            JSONObject obj = new JSONObject(decryptedJson);
            title = obj.optString("title", null);
            body = obj.optString("body", null);
        } catch (Exception e) {
            Log.w(TAG, "decrypted payload was not the expected JSON shape", e);
            return;
        }
        if (title == null) {
            Log.w(TAG, "decrypted payload had no title — nothing to show");
            return;
        }

        showNotification(title, body);
    }

    private void showNotification(String title, String body) {
        Context context = getApplicationContext();
        NotificationManagerCompat manager = NotificationManagerCompat.from(context);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannelCompat channel = new NotificationChannelCompat.Builder(
                NOTIFICATION_CHANNEL_ID,
                NotificationManagerCompat.IMPORTANCE_DEFAULT
            )
                .setName("Sovereign")
                .build();
            manager.createNotificationChannel(channel);
        }

        NotificationCompat.Builder builder = new NotificationCompat.Builder(context, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(context.getApplicationInfo().icon)
            .setContentTitle(title)
            .setAutoCancel(true);
        if (body != null) {
            builder.setContentText(body);
        }

        try {
            manager.notify((int) System.currentTimeMillis(), builder.build());
        } catch (SecurityException e) {
            // POST_NOTIFICATIONS was revoked between registration and this
            // push arriving — same defensive catch BridgeCapabilities'
            // notificationsNative already applies for the identical race.
            Log.w(TAG, "POST_NOTIFICATIONS not granted — dropping notification", e);
        }
    }
}
