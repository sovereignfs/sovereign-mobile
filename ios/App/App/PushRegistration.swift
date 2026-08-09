import CryptoKit
import Foundation
import UserNotifications
import WebKit

/// Native mobile push registration (RFC 0087, workstream 0005 leg 4).
///
/// **Deliberately entirely native — no page-JS involvement, and no new
/// `sovereignBridge` capability.** Two reasons, both hard rules:
///
/// 1. This shell's WebView has no isolation between "shell chrome" JS and
///    plugin JS — they run in the same page context once a remote instance
///    is loaded (unlike, say, an iframed plugin model). Any capability
///    reachable from `window.__SOVEREIGN_BRIDGE__` is therefore reachable by
///    *any* plugin, not just trusted shell code. RFC 0083 §7 already
///    establishes that this repo's `secureStorage`-shaped concerns must
///    never be plugin-facing for exactly this reason — the push encryption
///    keypair is exactly such a concern.
/// 2. `AGENTS.md`'s device bridge rules: "A new device capability is a
///    `sovereign` monorepo change first, to RFC 0083's registry, then a
///    `sovereign-mobile` PR... Do not add a Capacitor plugin call reachable
///    from page JS without a corresponding registry entry." No such registry
///    entry exists for this feature, and this design doesn't need one.
///
/// The opt-in/out UX is simply iOS's own notification permission prompt —
/// no custom in-app toggle (the minimal-shell philosophy's "no product
/// features in the shell" also argues against inventing one).
///
/// **Known gap, documented rather than half-implemented:** revocation on
/// sign-out or instance removal is not implemented in this pass — both are
/// page-JS-only actions today, and reliably detecting them from native code
/// (e.g. polling for the session cookie disappearing) was judged not worth
/// building speculatively. A stale token still self-heals: the relay reports
/// `invalid_token` once the app is reinstalled/the token rotates, and
/// `runtime/src/push.ts` already prunes it (leg 3).
enum PushRegistration {
    private static let lastRegisteredUrlDefaultsKey = "sovereign.push.lastRegisteredUrl"

    // MARK: - Entry points (called from AppDelegate)

    /// Call from `applicationDidBecomeActive`. Idempotent and cheap to call
    /// on every foreground — does nothing beyond one authorization-status
    /// check unless there's actually a new instance to register with.
    static func attemptRegistrationIfNeeded() {
        guard let activeUrl = activeInstanceURL() else { return }

        UNUserNotificationCenter.current().getNotificationSettings { settings in
            switch settings.authorizationStatus {
            case .authorized, .provisional:
                registerForRemoteNotificationsIfNeeded(activeUrl: activeUrl)
            case .notDetermined:
                UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound, .badge]) { granted, _ in
                    guard granted else { return }
                    registerForRemoteNotificationsIfNeeded(activeUrl: activeUrl)
                }
            case .denied, .ephemeral:
                break
            @unknown default:
                break
            }
        }
    }

    private static func registerForRemoteNotificationsIfNeeded(activeUrl: URL) {
        // Re-registering with APNs when the active instance hasn't changed
        // and we already hold a registration is harmless (APNs returns the
        // same token) but pointless network traffic — skip it.
        let defaults = UserDefaults.standard
        if defaults.string(forKey: lastRegisteredUrlDefaultsKey) == activeUrl.absoluteString {
            return
        }
        DispatchQueue.main.async {
            UIApplication.shared.registerForRemoteNotifications()
        }
    }

    /// Call from `application(_:didRegisterForRemoteNotificationsWithDeviceToken:)`.
    static func handleDeviceToken(_ deviceToken: Data) {
        guard let activeUrl = activeInstanceURL() else { return }
        let tokenHex = deviceToken.map { String(format: "%02x", $0) }.joined()

        guard let publicKey = getOrCreateKeyPair() else {
            NSLog("[PushRegistration] failed to generate/load the encryption keypair — aborting registration")
            return
        }

        cookieHeader(for: activeUrl) { cookieHeader in
            guard let cookieHeader = cookieHeader else {
                NSLog("[PushRegistration] no session cookie for \(activeUrl.host ?? "?") — user is not signed in yet")
                return
            }
            register(activeUrl: activeUrl, deviceToken: tokenHex, publicKey: publicKey, cookieHeader: cookieHeader)
        }
    }

    /// Call from `application(_:didFailToRegisterForRemoteNotificationsWithError:)`.
    static func handleRegistrationFailure(_ error: Error) {
        NSLog("[PushRegistration] APNs registration failed: \(error.localizedDescription)")
    }

    // MARK: - Keypair (Keychain, shared access group — see PushKeychain.swift)

    /// Returns the base64-encoded 65-byte uncompressed SEC1/X9.63 point
    /// (`0x04 ‖ X ‖ Y`) — the exact format `runtime/src/push-encryption.ts`
    /// expects. **Must be `.x963Representation`, not `.rawRepresentation`**
    /// — found empirically, not assumed: `rawRepresentation` is CryptoKit's
    /// own 64-byte `X ‖ Y` encoding with no leading `0x04`, confirmed by a
    /// real cross-language round-trip against the Node.js server code
    /// throwing "Failed to read asymmetric key" on the 64-byte form and
    /// succeeding once switched to `x963Representation`'s 65 bytes.
    /// Generates and stores a new private key on first call; returns the
    /// existing one's public key on every call after.
    private static func getOrCreateKeyPair() -> String? {
        if let existing = PushKeychain.loadPrivateKey() {
            return existing.publicKey.x963Representation.base64EncodedString()
        }
        let newKey = P256.KeyAgreement.PrivateKey()
        guard PushKeychain.storePrivateKey(newKey) else { return nil }
        return newKey.publicKey.x963Representation.base64EncodedString()
    }

    // MARK: - Active instance + session cookie

    /// Reads the same `sovereign.activeUrl` value `src/store.ts` writes via
    /// `@capacitor/preferences` — that plugin stores directly in
    /// `UserDefaults.standard` under a `"CapacitorStorage."` prefix
    /// (verified against `@capacitor/preferences`'s actual iOS source, not
    /// assumed), so this reads it with no IPC or JS round-trip needed.
    private static func activeInstanceURL() -> URL? {
        guard let raw = UserDefaults.standard.string(forKey: "CapacitorStorage.sovereign.activeUrl"),
              let url = URL(string: raw)
        else {
            return nil
        }
        return url
    }

    /// All cookies the WebView holds for `url`'s host, joined into one
    /// `Cookie:` header value — not just a single named cookie, so this
    /// keeps working regardless of exactly which cookie(s) better-auth's
    /// session actually depends on.
    private static func cookieHeader(for url: URL, completion: @escaping (String?) -> Void) {
        guard let host = url.host else {
            completion(nil)
            return
        }
        WKWebsiteDataStore.default().httpCookieStore.getAllCookies { cookies in
            let matching = cookies.filter { cookie in
                host == cookie.domain || host.hasSuffix("." + cookie.domain.trimmingCharacters(in: CharacterSet(charactersIn: ".")))
            }
            guard !matching.isEmpty else {
                completion(nil)
                return
            }
            let header = matching.map { "\($0.name)=\($0.value)" }.joined(separator: "; ")
            completion(header)
        }
    }

    // MARK: - Registration HTTP call

    private static func register(activeUrl: URL, deviceToken: String, publicKey: String, cookieHeader: String) {
        guard let endpoint = URL(string: "/api/account/push-device-token", relativeTo: activeUrl) else { return }
        var request = URLRequest(url: endpoint)
        request.httpMethod = "POST"
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.setValue(cookieHeader, forHTTPHeaderField: "Cookie")
        request.httpBody = try? JSONSerialization.data(withJSONObject: [
            "platform": "ios",
            "deviceToken": deviceToken,
            "publicKey": publicKey,
        ])

        URLSession.shared.dataTask(with: request) { data, response, error in
            if let error = error {
                NSLog("[PushRegistration] registration request failed: \(error.localizedDescription)")
                return
            }
            guard let http = response as? HTTPURLResponse, (200...299).contains(http.statusCode) else {
                let status = (response as? HTTPURLResponse)?.statusCode ?? -1
                NSLog("[PushRegistration] registration rejected with status \(status)")
                return
            }
            UserDefaults.standard.set(activeUrl.absoluteString, forKey: lastRegisteredUrlDefaultsKey)
            NSLog("[PushRegistration] registered device token with \(activeUrl.host ?? "?")")
        }.resume()
    }
}
