import AVFoundation
import Foundation
import LocalAuthentication
import PhotosUI
import UIKit
import UserNotifications
import WebKit

/// The Capacitor transport of `@sovereignfs/bridge` (RFC 0083, workstream
/// 0003 leg 4) — a single narrow message handler, registered under
/// `BridgeMessageHandler.handlerName`, that the injected
/// `window.__SOVEREIGN_BRIDGE__` object (see `MainViewController`'s
/// `bridgeScript()`) posts to for every `sdk.device.*` capability call.
///
/// This handler is only ever installed on the `WKUserContentController`
/// while the WebView is showing the loaded *remote* instance — never
/// alongside Capacitor's own `"bridge"` handler or `window.Capacitor`
/// object, both of which are removed for that navigation. See
/// `MainViewController`'s navigation-boundary script swap for why: Capacitor
/// injects its global bridge as a WebView-level `WKUserScript` with no
/// origin scoping (confirmed against `@capacitor/ios` 8.4.2's
/// `JSExport.exportCapacitorGlobalJS`/`exportJS`), so genuinely withholding
/// it from the loaded instance requires actively removing it, not just
/// declining to reference it from page JS.
final class BridgeMessageHandler: NSObject, WKScriptMessageHandler {
    static let handlerName = "sovereignBridge"

    /// Set once from `MainViewController.capacitorDidLoad()` — `camera.photo`
    /// (task 20.6) is the only capability that needs to present a view
    /// controller modally, so this is `weak` (no ownership cycle back to the
    /// view controller that owns this handler) and `nil` until then.
    weak var presenter: UIViewController?

    func userContentController(_ userContentController: WKUserContentController, didReceive message: WKScriptMessage) {
        guard let webView = message.webView,
              let body = message.body as? [String: Any],
              let id = body["id"] as? String,
              let capability = body["capability"] as? String
        else {
            return
        }
        let payload = body["payload"] as? [String: Any] ?? [:]

        switch capability {
        case "haptics.impact":
            respond(webView, id: id, result: BridgeCapabilities.hapticsImpact(payload: payload))
        case "notifications.native":
            BridgeCapabilities.notificationsNative(payload: payload) { result in
                DispatchQueue.main.async {
                    self.respond(webView, id: id, result: result)
                }
            }
        case "camera.photo":
            guard let presenter = presenter else {
                respond(webView, id: id, result: ["status": "failed", "error": "no presenter available"])
                return
            }
            BridgeCapabilities.cameraPhoto(payload: payload, presenter: presenter) { result in
                DispatchQueue.main.async {
                    self.respond(webView, id: id, result: result)
                }
            }
        case "biometrics.confirm":
            BridgeCapabilities.biometricsConfirm(payload: payload) { result in
                DispatchQueue.main.async {
                    self.respond(webView, id: id, result: result)
                }
            }
        case "secureStorage":
            SecureDatabase.handle(payload: payload) { result in
                self.respond(webView, id: id, result: result)
            }
        default:
            respond(webView, id: id, result: ["status": "unavailable", "capability": capability])
        }
    }

    private func respond(_ webView: WKWebView, id: String, result: [String: Any]) {
        let envelope: [String: Any] = ["id": id, "result": result]
        guard let data = try? JSONSerialization.data(withJSONObject: envelope),
              let json = String(data: data, encoding: .utf8)
        else {
            return
        }
        webView.evaluateJavaScript("window.__sovereignBridgeResolve__ && window.__sovereignBridgeResolve__(\(json));")
    }
}

/// The actual capability implementations, kept separate from the message
/// plumbing above — mirrors `sovereign-desktop`'s `src-tauri/src/bridge.rs`
/// splitting `bridge_invoke`'s dispatch from `notify()`.
///
/// `notifications.native`, `camera.photo`'s `"camera"` source, and
/// `biometrics.confirm` are the capabilities with real permission/enrollment
/// handling (`haptics.impact` and `camera.photo`'s `"library"` source need
/// none, matching the desktop transport and RFC 0083 §7).
/// `getPermission()`/`requestPermission()`
/// (`packages/sdk/src/device-client.ts` in the monorepo) report `'granted'`
/// unconditionally on this transport — there is no separate permission-query
/// action here either, for the same reason as desktop: the OS gates the
/// real permission inline, at the point this capability actually runs.
enum BridgeCapabilities {
    static func hapticsImpact(payload: [String: Any]) -> [String: Any] {
        let style = payload["style"] as? String ?? "medium"
        let feedbackStyle: UIImpactFeedbackGenerator.FeedbackStyle
        switch style {
        case "light": feedbackStyle = .light
        case "heavy": feedbackStyle = .heavy
        default: feedbackStyle = .medium
        }
        UIImpactFeedbackGenerator(style: feedbackStyle).impactOccurred()
        return ["status": "ok", "value": NSNull()]
    }

    static func notificationsNative(payload: [String: Any], completion: @escaping ([String: Any]) -> Void) {
        guard let title = payload["title"] as? String else {
            completion(["status": "failed", "error": "missing required \"title\" field"])
            return
        }
        let body = payload["body"] as? String

        let center = UNUserNotificationCenter.current()
        center.getNotificationSettings { settings in
            switch settings.authorizationStatus {
            case .denied:
                completion(["status": "denied"])
            case .notDetermined:
                center.requestAuthorization(options: [.alert, .sound]) { granted, _ in
                    if granted {
                        scheduleAndComplete(title: title, body: body, completion: completion)
                    } else {
                        completion(["status": "denied"])
                    }
                }
            default:
                scheduleAndComplete(title: title, body: body, completion: completion)
            }
        }
    }

    private static func scheduleAndComplete(
        title: String, body: String?, completion: @escaping ([String: Any]) -> Void
    ) {
        let content = UNMutableNotificationContent()
        content.title = title
        if let body = body {
            content.body = body
        }
        // `trigger: nil` fires as close to immediately as UNUserNotificationCenter
        // allows — this is the "show a notification now" capability, not a
        // scheduled reminder.
        let request = UNNotificationRequest(identifier: UUID().uuidString, content: content, trigger: nil)
        UNUserNotificationCenter.current().add(request) { error in
            if let error = error {
                completion(["status": "failed", "error": error.localizedDescription])
            } else {
                completion(["status": "ok", "value": NSNull()])
            }
        }
    }

    /// `camera.photo` (task 20.6). `payload["source"]` is `"library"`
    /// (default) or `"camera"`. Library goes through `PHPickerViewController`
    /// — out-of-process and permissionless in iOS 14+, matching
    /// `haptics.impact`'s "no manifest permission needed" posture (see
    /// Info.plist's doc comment: no `NSPhotoLibraryUsageDescription` is
    /// required for this API). Camera needs `AVCaptureDevice`'s runtime
    /// video-capture permission first, matching `notifications.native`'s
    /// permission-then-act shape.
    static func cameraPhoto(payload: [String: Any], presenter: UIViewController, completion: @escaping ([String: Any]) -> Void) {
        let source = payload["source"] as? String ?? "library"
        if source == "camera" {
            captureFromCamera(presenter: presenter, completion: completion)
        } else {
            pickFromLibrary(presenter: presenter, completion: completion)
        }
    }

    /// Strong reference kept alive only while a picker is on screen —
    /// `PHPickerViewController.delegate`/`UIImagePickerController.delegate`
    /// are both `weak`, so nothing else retains the coordinator between
    /// `present()` and the delegate callback firing.
    fileprivate static var activeCoordinator: CameraCoordinator?

    fileprivate static func releaseCoordinator(_ coordinator: CameraCoordinator) {
        if activeCoordinator === coordinator {
            activeCoordinator = nil
        }
    }

    fileprivate static func imageResult(_ image: UIImage) -> [String: Any] {
        guard let data = image.jpegData(compressionQuality: 0.85) else {
            return ["status": "failed", "error": "could not encode captured image"]
        }
        let base64 = data.base64EncodedString()
        return ["status": "ok", "value": ["dataUrl": "data:image/jpeg;base64,\(base64)", "mimeType": "image/jpeg"]]
    }

    private static func pickFromLibrary(presenter: UIViewController, completion: @escaping ([String: Any]) -> Void) {
        var config = PHPickerConfiguration(photoLibrary: .shared())
        config.filter = .images
        config.selectionLimit = 1
        let picker = PHPickerViewController(configuration: config)
        let coordinator = CameraCoordinator(completion: completion)
        activeCoordinator = coordinator
        picker.delegate = coordinator
        presenter.present(picker, animated: true)
    }

    private static func captureFromCamera(presenter: UIViewController, completion: @escaping ([String: Any]) -> Void) {
        guard UIImagePickerController.isSourceTypeAvailable(.camera) else {
            completion(["status": "unavailable", "capability": "camera.photo"])
            return
        }
        switch AVCaptureDevice.authorizationStatus(for: .video) {
        case .authorized:
            presentCamera(presenter: presenter, completion: completion)
        case .notDetermined:
            AVCaptureDevice.requestAccess(for: .video) { granted in
                DispatchQueue.main.async {
                    if granted {
                        presentCamera(presenter: presenter, completion: completion)
                    } else {
                        completion(["status": "denied"])
                    }
                }
            }
        default:
            completion(["status": "denied"])
        }
    }

    private static func presentCamera(presenter: UIViewController, completion: @escaping ([String: Any]) -> Void) {
        let picker = UIImagePickerController()
        picker.sourceType = .camera
        let coordinator = CameraCoordinator(completion: completion)
        activeCoordinator = coordinator
        picker.delegate = coordinator
        presenter.present(picker, animated: true)
    }

    /// `biometrics.confirm` (task 20.7) — Face ID / Touch ID via
    /// `LocalAuthentication`. A **local presence confirmation only, never a
    /// session or platform-auth grant** — see
    /// docs/adrs/0003-cookie-in-webview-auth.md; this never touches
    /// Sovereign's own auth state. `canEvaluatePolicy` first distinguishes
    /// "no biometrics enrolled/available on this device" (`unavailable`, a
    /// capability-level fact) from an actual prompt outcome
    /// (`ok`/`denied`/`dismissed`) — matching `camera.photo`'s "no camera
    /// hardware" vs. "permission declined" split.
    static func biometricsConfirm(payload: [String: Any], completion: @escaping ([String: Any]) -> Void) {
        let context = LAContext()
        var evaluationError: NSError?
        guard context.canEvaluatePolicy(.deviceOwnerAuthenticationWithBiometrics, error: &evaluationError) else {
            completion(["status": "unavailable", "capability": "biometrics.confirm"])
            return
        }

        let reason = (payload["reason"] as? String) ?? "Confirm it's you"
        context.evaluatePolicy(.deviceOwnerAuthenticationWithBiometrics, localizedReason: reason) { success, error in
            DispatchQueue.main.async {
                if success {
                    completion(["status": "ok", "value": NSNull()])
                    return
                }
                guard let laError = error as? LAError else {
                    completion(["status": "failed", "error": error?.localizedDescription ?? "biometric evaluation failed"])
                    return
                }
                switch laError.code {
                case .userCancel, .appCancel, .systemCancel, .userFallback:
                    completion(["status": "dismissed"])
                case .authenticationFailed:
                    completion(["status": "denied"])
                case .biometryNotAvailable, .biometryNotEnrolled, .biometryLockout:
                    // Lockout (too many failed attempts) is device-transient, not
                    // this specific attempt being declined — closer to "the
                    // capability isn't usable right now" than "denied".
                    completion(["status": "unavailable", "capability": "biometrics.confirm"])
                default:
                    completion(["status": "failed", "error": laError.localizedDescription])
                }
            }
        }
    }
}

/// Delegate object for both `camera.photo` picker flows — a single class
/// rather than two since `PHPickerViewControllerDelegate` and
/// `UIImagePickerControllerDelegate` declare no conflicting requirements,
/// and `BridgeCapabilities.activeCoordinator` only needs to hold one type.
private final class CameraCoordinator: NSObject, PHPickerViewControllerDelegate, UIImagePickerControllerDelegate,
    UINavigationControllerDelegate
{
    private let completion: ([String: Any]) -> Void

    init(completion: @escaping ([String: Any]) -> Void) {
        self.completion = completion
    }

    // MARK: PHPickerViewControllerDelegate (library)

    func picker(_ picker: PHPickerViewController, didFinishPicking results: [PHPickerResult]) {
        picker.dismiss(animated: true)
        BridgeCapabilities.releaseCoordinator(self)
        guard let provider = results.first?.itemProvider, provider.canLoadObject(ofClass: UIImage.self) else {
            completion(["status": "dismissed"])
            return
        }
        provider.loadObject(ofClass: UIImage.self) { object, _ in
            DispatchQueue.main.async {
                guard let image = object as? UIImage else {
                    self.completion(["status": "failed", "error": "could not load selected image"])
                    return
                }
                self.completion(BridgeCapabilities.imageResult(image))
            }
        }
    }

    // MARK: UIImagePickerControllerDelegate (camera)

    func imagePickerController(
        _ picker: UIImagePickerController,
        didFinishPickingMediaWithInfo info: [UIImagePickerController.InfoKey: Any]
    ) {
        picker.dismiss(animated: true)
        BridgeCapabilities.releaseCoordinator(self)
        guard let image = info[.originalImage] as? UIImage else {
            completion(["status": "failed", "error": "no image captured"])
            return
        }
        completion(BridgeCapabilities.imageResult(image))
    }

    func imagePickerControllerDidCancel(_ picker: UIImagePickerController) {
        picker.dismiss(animated: true)
        BridgeCapabilities.releaseCoordinator(self)
        completion(["status": "dismissed"])
    }
}
