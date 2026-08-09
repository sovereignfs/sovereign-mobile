import CryptoKit
import Foundation
import Security

/// Shared Keychain access for the push encryption keypair (RFC 0087,
/// workstream 0005 leg 4) — deliberately no `UIKit`/`WebKit` import, since
/// this file is compiled into **both** the main `App` target and the
/// `PushNotificationService` extension target (an app extension cannot link
/// `UIApplication`-touching code at all). `PushRegistration.swift` (main app
/// only) generates and stores the key; `NotificationService.swift`
/// (extension only) only ever reads it — neither target duplicates this
/// logic, both reference this one file.
///
/// Reachable from the extension only because both targets' own
/// `.entitlements` files declare the identical
/// `keychain-access-groups` entry — see `App.entitlements` and
/// `PushNotificationService/PushNotificationService.entitlements`.
enum PushKeychain {
    private static let keyTag = "fs.sovereign.mobile.push-encryption-key".data(using: .utf8)!
    private static let keychainAccessGroupSuffix = "fs.sovereign.mobile.shared"

    static func loadPrivateKey() -> P256.KeyAgreement.PrivateKey? {
        var query = keychainQuery()
        query[kSecReturnData as String] = true
        var item: CFTypeRef?
        guard SecItemCopyMatching(query as CFDictionary, &item) == errSecSuccess,
              let data = item as? Data
        else {
            return nil
        }
        return try? P256.KeyAgreement.PrivateKey(rawRepresentation: data)
    }

    static func storePrivateKey(_ key: P256.KeyAgreement.PrivateKey) -> Bool {
        var query = keychainQuery()
        query[kSecValueData as String] = key.rawRepresentation
        query[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlock
        let status = SecItemAdd(query as CFDictionary, nil)
        return status == errSecSuccess
    }

    private static func keychainQuery() -> [String: Any] {
        [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: "fs.sovereign.mobile.push",
            kSecAttrGeneric as String: keyTag,
            kSecAttrAccessGroup as String: "$(AppIdentifierPrefix)" + keychainAccessGroupSuffix,
        ]
    }
}
