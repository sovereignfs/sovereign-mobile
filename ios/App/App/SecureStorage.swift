import Foundation
import LocalAuthentication
import Security

/// `secureStorage` capability (task 20.13, sovereign RFC 0093 §2) — the
/// Capacitor transport of `@sovereignfs/bridge`'s per-plugin encrypted
/// key-value store, gated behind a live biometric-or-device-passcode
/// prompt on read. Backed directly by the iOS Keychain's own per-item
/// access control (`kSecAttrAccessControl` = `.userPresence`) rather than a
/// wrap-then-store-elsewhere scheme — Keychain items are already encrypted
/// at rest and access-controlled by the OS, so there is nothing left for
/// this code to add cryptographically; it only shapes the query.
///
/// `.userPresence` (not `.biometryCurrentSet`/`.biometryAny`) is
/// deliberate — RFC 0093 §5 explicitly rejects biometric-only gating,
/// which locks out a user with no enrolled Face ID/Touch ID but a device
/// passcode. `.userPresence` accepts either.
///
/// One capability name, not one per CRUD operation — `payload["op"]`
/// distinguishes `get`/`set`/`remove`/`keys`/`clear`, matching
/// `packages/sdk/src/device-client.ts`'s `secureStorage` shape in the
/// `sovereign` monorepo exactly (see that file's own doc comment for why).
///
/// Writes are **not** gated by the prompt — creating a Keychain item with
/// `kSecAttrAccessControl` set does not itself require authentication
/// (matching how the system's own Keychain/password-manager UI lets you
/// save a new password without Face ID); only later *reads* trigger the
/// system sheet. This also fits how the one real caller works today: the
/// Device Storage Key is written moments after the user already completed
/// a biometric/passcode ceremony to enroll it (`sovereign`'s Account →
/// Security flow), so re-prompting on that same write would add nothing.
enum SecureStorage {
    private static let service = "fs.sovereign.mobile.secureStorage"

    /// How long a successful prompt is reused before the next read prompts
    /// again — matches `packages/sdk/src/device-only-storage.ts`'s
    /// `DEFAULT_RE_LOCK_POLICY` ('5m') in the `sovereign` monorepo. Fixed
    /// for now; wiring the user's actual, adjustable re-lock preference
    /// through to this constant is deferred (see epic task 1.22's
    /// re-lock-enforcement follow-up).
    private static let reuseWindow: TimeInterval = 300

    private static var sharedContext: LAContext?
    private static var contextStartedAt: Date?

    /// The context to authenticate with for this call — a fresh one if
    /// none exists yet or `reuseWindow` has elapsed since the last one
    /// started, otherwise the same instance a prior call already
    /// authenticated. Reuse only skips re-prompting when the *same*
    /// `LAContext` instance is passed to a later Keychain query via
    /// `kSecUseAuthenticationContext` — this is what makes that true across
    /// calls, not device-wide state.
    ///
    /// Not `private` — `SecureDatabase.swift` shares this exact session
    /// window so the Device Storage Key database and this file's own
    /// Keychain items unlock/re-lock together as one session, rather than
    /// each keeping an independently-timed copy of the same 300s policy.
    static func activeContext() -> LAContext {
        if let context = sharedContext,
            let startedAt = contextStartedAt,
            Date().timeIntervalSince(startedAt) < reuseWindow
        {
            return context
        }
        let context = LAContext()
        context.touchIDAuthenticationAllowableReuseDuration = min(
            reuseWindow, LATouchIDAuthenticationMaximumAllowableReuseDuration
        )
        sharedContext = context
        contextStartedAt = Date()
        return context
    }

    /// Discards the shared context so the next read always prompts fresh.
    /// Not yet called from anywhere — a real re-lock-on-background hook
    /// needs the same session-lifecycle wiring the re-lock-enforcement
    /// follow-up covers; exposed now so that work has something to call.
    static func invalidateSession() {
        sharedContext = nil
        contextStartedAt = nil
    }

    static func handle(payload: [String: Any], completion: @escaping ([String: Any]) -> Void) {
        guard let op = payload["op"] as? String, let pluginId = payload["pluginId"] as? String else {
            completion(["status": "failed", "error": "missing required \"op\" or \"pluginId\" field"])
            return
        }

        DispatchQueue.global(qos: .userInitiated).async {
            let result: [String: Any]
            switch op {
            case "get":
                if let key = payload["key"] as? String {
                    result = get(pluginId: pluginId, key: key)
                } else {
                    result = ["status": "failed", "error": "missing required \"key\" field"]
                }
            case "set":
                if let key = payload["key"] as? String {
                    result = set(pluginId: pluginId, key: key, value: payload["value"])
                } else {
                    result = ["status": "failed", "error": "missing required \"key\" field"]
                }
            case "remove":
                if let key = payload["key"] as? String {
                    result = remove(pluginId: pluginId, key: key)
                } else {
                    result = ["status": "failed", "error": "missing required \"key\" field"]
                }
            case "keys":
                result = listKeys(pluginId: pluginId)
            case "clear":
                result = clear(pluginId: pluginId)
            default:
                result = ["status": "failed", "error": "unknown op \"\(op)\""]
            }
            DispatchQueue.main.async {
                completion(result)
            }
        }
    }

    /// Whether this device can create a `.userPresence`-controlled item at
    /// all right now — no passcode and no biometric enrolled means the OS
    /// refuses, matching sovereign RFC 0093 §5 / epic task 1.22's
    /// no-device-passcode hard-block case. Surfaced as `unavailable` here,
    /// same status the web transport's
    /// `isUserVerifyingPlatformAuthenticatorAvailable()` reports for the
    /// identical condition.
    ///
    /// Not `private` — `SecureDatabase.swift` runs the identical check
    /// before touching its own Keychain-held database key.
    static func canUseDeviceAuth() -> Bool {
        LAContext().canEvaluatePolicy(.deviceOwnerAuthentication, error: nil)
    }

    /// Not `private` — `SecureDatabase.swift` protects its database key
    /// with the exact same access-control shape as every value this file
    /// stores.
    static func makeAccessControl() -> SecAccessControl? {
        SecAccessControlCreateWithFlags(
            nil,
            kSecAttrAccessibleWhenUnlockedThisDeviceOnly,
            .userPresence,
            nil
        )
    }

    private static func baseQuery(pluginId: String, key: String) -> [String: Any] {
        [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: "\(pluginId)::\(key)",
        ]
    }

    private static func get(pluginId: String, key: String) -> [String: Any] {
        guard canUseDeviceAuth() else {
            return ["status": "unavailable", "capability": "secureStorage"]
        }
        var query = baseQuery(pluginId: pluginId, key: key)
        query[kSecReturnData as String] = true
        query[kSecUseAuthenticationContext as String] = activeContext()

        var item: CFTypeRef?
        let status = SecItemCopyMatching(query as CFDictionary, &item)
        switch status {
        case errSecSuccess:
            guard let data = item as? Data,
                let value = try? JSONSerialization.jsonObject(with: data, options: [.fragmentsAllowed])
            else {
                return ["status": "failed", "error": "stored value could not be decoded"]
            }
            return ["status": "ok", "value": value]
        case errSecItemNotFound:
            return ["status": "ok", "value": NSNull()]
        case errSecUserCanceled, errSecAuthFailed:
            return ["status": "dismissed"]
        default:
            return ["status": "failed", "error": "Keychain read failed (\(status))"]
        }
    }

    private static func set(pluginId: String, key: String, value: Any?) -> [String: Any] {
        guard canUseDeviceAuth() else {
            return ["status": "unavailable", "capability": "secureStorage"]
        }
        guard let accessControl = makeAccessControl() else {
            return ["status": "failed", "error": "could not create access control"]
        }
        let jsonValue: Any = value ?? NSNull()
        guard let data = try? JSONSerialization.data(withJSONObject: jsonValue, options: [.fragmentsAllowed]) else {
            return ["status": "failed", "error": "value could not be encoded"]
        }

        // Delete any existing item first — SecItemAdd fails on a duplicate,
        // and locating an existing access-controlled item via SecItemUpdate
        // would itself need a query, with no benefit over a clean add.
        _ = SecItemDelete(baseQuery(pluginId: pluginId, key: key) as CFDictionary)

        var addQuery = baseQuery(pluginId: pluginId, key: key)
        addQuery[kSecValueData as String] = data
        addQuery[kSecAttrAccessControl as String] = accessControl

        let status = SecItemAdd(addQuery as CFDictionary, nil)
        if status == errSecSuccess {
            return ["status": "ok", "value": NSNull()]
        }
        return ["status": "failed", "error": "Keychain write failed (\(status))"]
    }

    private static func remove(pluginId: String, key: String) -> [String: Any] {
        let status = SecItemDelete(baseQuery(pluginId: pluginId, key: key) as CFDictionary)
        if status == errSecSuccess || status == errSecItemNotFound {
            return ["status": "ok", "value": NSNull()]
        }
        return ["status": "failed", "error": "Keychain delete failed (\(status))"]
    }

    /// Attribute-only enumeration (`kSecReturnAttributes`, not
    /// `kSecReturnData`) — listing which keys exist does not release any
    /// stored value, so this does not require authentication, matching how
    /// the system Keychain/password-manager UI lists saved item names
    /// without Face ID.
    private static func listKeys(pluginId: String) -> [String: Any] {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecMatchLimit as String: kSecMatchLimitAll,
            kSecReturnAttributes as String: true,
        ]
        var items: CFTypeRef?
        let status = SecItemCopyMatching(query as CFDictionary, &items)
        if status == errSecItemNotFound {
            return ["status": "ok", "value": []]
        }
        guard status == errSecSuccess, let results = items as? [[String: Any]] else {
            return ["status": "failed", "error": "Keychain enumeration failed (\(status))"]
        }
        let prefix = "\(pluginId)::"
        let keys = results.compactMap { entry -> String? in
            guard let account = entry[kSecAttrAccount as String] as? String, account.hasPrefix(prefix) else {
                return nil
            }
            return String(account.dropFirst(prefix.count))
        }
        return ["status": "ok", "value": keys]
    }

    private static func clear(pluginId: String) -> [String: Any] {
        let keysResult = listKeys(pluginId: pluginId)
        guard let keys = keysResult["value"] as? [String] else {
            return keysResult
        }
        for key in keys {
            _ = SecItemDelete(baseQuery(pluginId: pluginId, key: key) as CFDictionary)
        }
        return ["status": "ok", "value": NSNull()]
    }
}
