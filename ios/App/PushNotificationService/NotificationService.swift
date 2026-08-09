import UserNotifications

/// iOS Notification Service Extension (RFC 0087, workstream 0005 leg 4) —
/// the OS launches this as a separate, short-lived process (not the main
/// app) for every incoming push whose APNs payload sets
/// `"mutable-content": 1` (see `apps/relay/src/apns.ts`'s outer envelope),
/// giving it up to ~30 seconds to modify the notification content before
/// the OS displays it. This is the only way to decrypt a payload before
/// display — a foreground/background app delegate callback cannot intercept
/// or modify the banner the OS is about to show.
///
/// Reads the same Keychain-stored private key `PushRegistration.swift`
/// (main app target) generates, via the `keychain-access-groups`
/// entitlement both targets' `.entitlements` files declare identically.
class NotificationService: UNNotificationServiceExtension {
    private var contentHandler: ((UNNotificationContent) -> Void)?
    private var bestAttemptContent: UNMutableNotificationContent?

    override func didReceive(
        _ request: UNNotificationRequest,
        withContentHandler contentHandler: @escaping (UNNotificationContent) -> Void
    ) {
        self.contentHandler = contentHandler
        let bestAttemptContent = (request.content.mutableCopy() as? UNMutableNotificationContent) ?? UNMutableNotificationContent()
        self.bestAttemptContent = bestAttemptContent

        guard let encryptedPayload = request.content.userInfo["encryptedPayload"] as? String else {
            // Not one of ours (or a malformed push) — display the OS-provided
            // content unchanged rather than silently dropping it.
            contentHandler(bestAttemptContent)
            return
        }

        do {
            let decryptedJson = try PushCrypto.decrypt(wireBase64: encryptedPayload)
            guard let data = decryptedJson.data(using: .utf8),
                  let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any]
            else {
                NSLog("[NotificationService] decrypted payload was not the expected JSON shape")
                contentHandler(bestAttemptContent)
                return
            }
            if let title = obj["title"] as? String {
                bestAttemptContent.title = title
            }
            if let body = obj["body"] as? String {
                bestAttemptContent.body = body
            }
        } catch {
            // Falls through with the placeholder content (a blank-ish title,
            // per apps/relay/src/apns.ts's outer envelope) rather than
            // showing nothing — a visibly-broken notification is more
            // debuggable than a silently missing one.
            NSLog("[NotificationService] decrypt failed: \(error)")
        }

        contentHandler(bestAttemptContent)
    }

    override func serviceExtensionTimeWillExpire() {
        // Apple's contract: called shortly before the ~30s time budget runs
        // out. Must call the handler with *something* here, or no
        // notification is shown at all — deliver whatever attempt we have,
        // decrypted or not.
        if let contentHandler = contentHandler, let bestAttemptContent = bestAttemptContent {
            contentHandler(bestAttemptContent)
        }
    }
}
