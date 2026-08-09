package fs.sovereign.mobile;

import android.app.Activity;
import android.content.Context;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.util.Base64;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.PickVisualMediaRequest;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.biometric.BiometricManager;
import androidx.biometric.BiometricPrompt;
import androidx.core.app.NotificationChannelCompat;
import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;
import androidx.fragment.app.FragmentActivity;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.function.Consumer;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The actual capability implementations for the Capacitor transport of
 * {@code @sovereignfs/bridge} (RFC 0083, workstream 0003 leg 4) — kept
 * separate from {@link BridgeMessageListener}'s message plumbing, mirroring
 * sovereign-desktop's {@code src-tauri/src/bridge.rs} splitting
 * {@code bridge_invoke}'s dispatch from {@code notify()}, and iOS's
 * {@code Bridge.swift} splitting {@code BridgeMessageHandler} from {@code
 * BridgeCapabilities}.
 *
 * {@code notifications.native}, {@code camera.photo}'s {@code "camera"}
 * source, and {@code biometrics.confirm} are the capabilities with real
 * permission/enrollment handling ({@code haptics.impact} and {@code
 * camera.photo}'s {@code "library"} source need none, matching both other
 * transports and RFC 0083 §7).
 * {@code getPermission()}/{@code requestPermission()}
 * ({@code packages/sdk/src/device-client.ts} in the monorepo) report
 * {@code 'granted'} unconditionally on this transport — there is no separate
 * permission-query action here either, for the same reason as desktop and
 * iOS: the OS gates the real permission inline, at the point this capability
 * actually runs.
 */
final class BridgeCapabilities {

    private static final String NOTIFICATION_CHANNEL_ID = "sovereign-bridge";

    private BridgeCapabilities() {}

    static JSONObject hapticsImpact(Context context, JSONObject payload) throws JSONException {
        String style = payload.optString("style", "medium");
        long durationMs;
        switch (style) {
            case "light":
                durationMs = 10;
                break;
            case "heavy":
                durationMs = 30;
                break;
            default:
                durationMs = 20;
        }

        Vibrator vibrator;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            VibratorManager manager = (VibratorManager) context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE);
            vibrator = manager != null ? manager.getDefaultVibrator() : null;
        } else {
            vibrator = (Vibrator) context.getSystemService(Context.VIBRATOR_SERVICE);
        }

        if (vibrator == null || !vibrator.hasVibrator()) {
            return unavailable("haptics.impact");
        }

        vibrator.vibrate(VibrationEffect.createOneShot(durationMs, VibrationEffect.DEFAULT_AMPLITUDE));
        return ok(JSONObject.NULL);
    }

    /**
     * Requests the Android 13+ (API 33) {@code POST_NOTIFICATIONS} runtime
     * permission if needed, then shows the notification. {@code activity}
     * and {@code permissionLauncher} come from {@link MainActivity} — the
     * launcher must be registered before the Activity reaches {@code
     * STARTED} (a field initializer there), so it cannot be created lazily
     * here.
     */
    static void notificationsNative(
        Activity activity,
        ActivityResultLauncher<String> permissionLauncher,
        JSONObject payload,
        Consumer<JSONObject> completion
    ) {
        String title = payload.optString("title", null);
        if (title == null) {
            completion.accept(failed("missing required \"title\" field"));
            return;
        }
        String body = payload.optString("body", null);

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            showNotification(activity, title, body, completion);
            return;
        }

        boolean granted =
            ContextCompat.checkSelfPermission(activity, android.Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED;
        if (granted) {
            showNotification(activity, title, body, completion);
            return;
        }

        MainActivity.setPendingNotificationPermissionCallback(result -> {
            if (Boolean.TRUE.equals(result)) {
                showNotification(activity, title, body, completion);
            } else {
                completion.accept(denied());
            }
        });
        permissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS);
    }

    private static void showNotification(Activity activity, String title, String body, Consumer<JSONObject> completion) {
        NotificationManagerCompat manager = NotificationManagerCompat.from(activity);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannelCompat channel = new NotificationChannelCompat.Builder(
                NOTIFICATION_CHANNEL_ID,
                NotificationManagerCompat.IMPORTANCE_DEFAULT
            )
                .setName("Sovereign")
                .build();
            manager.createNotificationChannel(channel);
        }

        NotificationCompat.Builder builder = new NotificationCompat.Builder(activity, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(activity.getApplicationInfo().icon)
            .setContentTitle(title)
            .setAutoCancel(true);
        if (body != null) {
            builder.setContentText(body);
        }

        try {
            manager.notify((int) System.currentTimeMillis(), builder.build());
            completion.accept(ok(JSONObject.NULL));
        } catch (SecurityException e) {
            // POST_NOTIFICATIONS was revoked between the check above and
            // this call (e.g. in Settings) — report denied, not a crash.
            completion.accept(denied());
        }
    }

    /**
     * {@code camera.photo} (task 20.6). {@code payload.source} is
     * {@code "library"} (default) or {@code "camera"}. Library goes through
     * the permissionless system photo picker
     * ({@code ActivityResultContracts.PickVisualMedia}) — no {@code
     * MainActivity} permission check needed, matching {@code haptics.impact}.
     * Camera needs the runtime {@code CAMERA} permission first, matching
     * {@code notifications.native}'s permission-then-act shape.
     *
     * Both flows end at {@link #readImageResult}, which reads the resulting
     * {@code content://} Uri into a base64 data URL — the same shape
     * {@code sdk.device.camera} (packages/sdk/src/device-client.ts) returns
     * on every transport, so plugin code never branches on platform.
     */
    static void cameraPhoto(MainActivity activity, JSONObject payload, Consumer<JSONObject> completion) {
        String source = payload.optString("source", "library");
        if ("camera".equals(source)) {
            captureFromCamera(activity, completion);
        } else {
            pickFromLibrary(activity, completion);
        }
    }

    private static void pickFromLibrary(MainActivity activity, Consumer<JSONObject> completion) {
        MainActivity.setPendingPhotoPickerCallback(uri -> {
            if (uri == null) {
                completion.accept(dismissed());
                return;
            }
            completion.accept(readImageResult(activity, uri));
        });
        activity
            .getPhotoPickerLauncher()
            .launch(
                new PickVisualMediaRequest.Builder()
                    .setMediaType(ActivityResultContracts.PickVisualMedia.ImageOnly.INSTANCE)
                    .build()
            );
    }

    private static void captureFromCamera(MainActivity activity, Consumer<JSONObject> completion) {
        boolean granted =
            ContextCompat.checkSelfPermission(activity, android.Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED;
        if (granted) {
            launchCamera(activity, completion);
            return;
        }

        MainActivity.setPendingCameraPermissionCallback(result -> {
            if (Boolean.TRUE.equals(result)) {
                launchCamera(activity, completion);
            } else {
                completion.accept(denied());
            }
        });
        activity.getCameraPermissionLauncher().launch(android.Manifest.permission.CAMERA);
    }

    private static void launchCamera(MainActivity activity, Consumer<JSONObject> completion) {
        File photoFile;
        Uri photoUri;
        try {
            photoFile = File.createTempFile("sovereign_capture_", ".jpg", activity.getCacheDir());
            photoUri = FileProvider.getUriForFile(activity, activity.getPackageName() + ".fileprovider", photoFile);
        } catch (IOException e) {
            completion.accept(failed("could not create temp file for camera capture"));
            return;
        }

        MainActivity.setPendingTakePictureCallback(success -> {
            if (!Boolean.TRUE.equals(success)) {
                photoFile.delete();
                completion.accept(dismissed());
                return;
            }
            completion.accept(readImageResult(activity, photoUri));
            photoFile.delete();
        });
        activity.getTakePictureLauncher().launch(photoUri);
    }

    private static JSONObject readImageResult(Context context, Uri uri) {
        try (InputStream input = context.getContentResolver().openInputStream(uri)) {
            if (input == null) {
                return failed("could not open captured image");
            }
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            int read;
            while ((read = input.read(chunk)) != -1) {
                buffer.write(chunk, 0, read);
            }
            String mimeType = context.getContentResolver().getType(uri);
            if (mimeType == null) {
                mimeType = "image/jpeg";
            }
            String base64 = Base64.encodeToString(buffer.toByteArray(), Base64.NO_WRAP);
            JSONObject value = new JSONObject()
                .put("dataUrl", "data:" + mimeType + ";base64," + base64)
                .put("mimeType", mimeType);
            return ok(value);
        } catch (IOException | JSONException e) {
            return failed("could not read captured image");
        }
    }

    /**
     * {@code biometrics.confirm} (task 20.7) — {@link BiometricPrompt}. A
     * <strong>local presence confirmation only, never a session or
     * platform-auth grant</strong> — see
     * docs/adrs/0003-cookie-in-webview-auth.md; this never touches
     * Sovereign's own auth state. {@link BiometricManager#canAuthenticate}
     * first distinguishes "no biometrics enrolled/available on this device"
     * ({@code unavailable}, a capability-level fact) from an actual prompt
     * outcome ({@code ok}/{@code denied}/{@code dismissed}) — matching
     * {@code camera.photo}'s "no camera hardware" vs. "permission declined"
     * split. Unlike the camera/notification permission flows above, no
     * {@code MainActivity} pending-callback field or pre-registered {@link
     * ActivityResultLauncher} is needed: {@link BiometricPrompt} owns its
     * own dialog and callback lifecycle once constructed against a {@link
     * FragmentActivity}.
     */
    static void biometricsConfirm(FragmentActivity activity, JSONObject payload, Consumer<JSONObject> completion) {
        BiometricManager biometricManager = BiometricManager.from(activity);
        int canAuthenticate = biometricManager.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG);
        if (canAuthenticate != BiometricManager.BIOMETRIC_SUCCESS) {
            completion.accept(unavailable("biometrics.confirm"));
            return;
        }

        String reason = payload.optString("reason", "Confirm it's you");
        BiometricPrompt.PromptInfo promptInfo = new BiometricPrompt.PromptInfo.Builder()
            .setTitle(reason)
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
            .setNegativeButtonText("Cancel")
            .build();

        BiometricPrompt prompt = new BiometricPrompt(
            activity,
            ContextCompat.getMainExecutor(activity),
            new BiometricPrompt.AuthenticationCallback() {
                @Override
                public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult result) {
                    completion.accept(ok(JSONObject.NULL));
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
                        case BiometricPrompt.ERROR_HW_NOT_PRESENT:
                        case BiometricPrompt.ERROR_HW_UNAVAILABLE:
                        case BiometricPrompt.ERROR_NO_SPACE:
                            // Device-transient/capability-level, not this specific
                            // attempt being declined — matches canAuthenticate()'s
                            // pre-check above, e.g. lockout after too many failures.
                            completion.accept(unavailable("biometrics.confirm"));
                            break;
                        default:
                            completion.accept(
                                failed(errString != null ? errString.toString() : "biometric authentication error")
                            );
                    }
                }

                // onAuthenticationFailed() (a single non-matching attempt) is
                // deliberately not overridden — the prompt stays open for retry,
                // this is not a terminal outcome.
            }
        );

        prompt.authenticate(promptInfo);
    }

    private static JSONObject ok(Object value) {
        try {
            return new JSONObject().put("status", "ok").put("value", value);
        } catch (JSONException e) {
            throw new RuntimeException(e);
        }
    }

    private static JSONObject unavailable(String capability) {
        try {
            return new JSONObject().put("status", "unavailable").put("capability", capability);
        } catch (JSONException e) {
            throw new RuntimeException(e);
        }
    }

    private static JSONObject denied() {
        try {
            return new JSONObject().put("status", "denied");
        } catch (JSONException e) {
            throw new RuntimeException(e);
        }
    }

    private static JSONObject dismissed() {
        try {
            return new JSONObject().put("status", "dismissed");
        } catch (JSONException e) {
            throw new RuntimeException(e);
        }
    }

    private static JSONObject failed(String error) {
        try {
            return new JSONObject().put("status", "failed").put("error", error);
        } catch (JSONException e) {
            throw new RuntimeException(e);
        }
    }
}
