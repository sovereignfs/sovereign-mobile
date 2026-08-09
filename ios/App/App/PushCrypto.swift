import CryptoKit
import Foundation

/// Decrypts a push payload encrypted by `runtime/src/push-encryption.ts`
/// (RFC 0087). Compiled into both the main `App` target and the
/// `PushNotificationService` extension target — no `UIKit`/`WebKit`
/// dependency, matching `PushKeychain.swift`.
///
/// **Wire format** (must match the server exactly — this is not
/// independently designed, it's the client half of an already-verified
/// scheme): base64 of the concatenation, in order:
/// `[65-byte ephemeral public key, SEC1/X9.63 uncompressed point] ‖
/// [12-byte AES-GCM IV] ‖ [16-byte AES-GCM auth tag] ‖ [ciphertext]`.
/// ECDH (P-256) between this device's stored private key and the embedded
/// ephemeral public key derives the shared secret; HKDF-SHA256 with the
/// fixed info string `"sovereign-push-v1"` derives the AES-256-GCM key.
enum PushCrypto {
    private static let hkdfInfo = "sovereign-push-v1".data(using: .utf8)!

    enum DecryptError: Error {
        case malformedWire
        case noStoredKey
    }

    /// Decrypts `wireBase64` using this device's stored private key
    /// (`PushKeychain.loadPrivateKey()`). Returns the decrypted UTF-8 JSON
    /// string. Throws rather than returning `nil` so callers can log/report
    /// *why* a specific push failed to decrypt — silent failure here would
    /// be a real notification quietly not shown, which is worse than a
    /// logged, generic fallback banner.
    static func decrypt(wireBase64: String) throws -> String {
        guard let wire = Data(base64Encoded: wireBase64), wire.count > 65 + 12 + 16 else {
            throw DecryptError.malformedWire
        }
        let ephemeralPublicKeyRaw = wire.subdata(in: 0..<65)
        let iv = wire.subdata(in: 65..<77)
        let authTag = wire.subdata(in: 77..<93)
        let ciphertext = wire.subdata(in: 93..<wire.count)

        guard let privateKey = PushKeychain.loadPrivateKey() else {
            throw DecryptError.noStoredKey
        }
        let ephemeralPublicKey = try P256.KeyAgreement.PublicKey(x963Representation: ephemeralPublicKeyRaw)
        let sharedSecret = try privateKey.sharedSecretFromKeyAgreement(with: ephemeralPublicKey)

        let aesKey = sharedSecret.hkdfDerivedSymmetricKey(
            using: SHA256.self,
            salt: Data(),
            sharedInfo: hkdfInfo,
            outputByteCount: 32
        )

        let sealedBox = try AES.GCM.SealedBox(
            nonce: AES.GCM.Nonce(data: iv),
            ciphertext: ciphertext,
            tag: authTag
        )
        let plaintext = try AES.GCM.open(sealedBox, using: aesKey)
        return String(decoding: plaintext, as: UTF8.self)
    }
}
