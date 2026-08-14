import Foundation
import LocalAuthentication
import SQLCipher
import Security

/// `secureStorage` capability (task 20.13, sovereign RFC 0093 §2) — the real
/// native backing for `@sovereignfs/bridge`'s per-plugin encrypted
/// key-value store: a single SQLCipher database file, keyed by a random
/// 256-bit key generated on-device and held in the Keychain behind
/// `kSecAccessControlUserPresence`, exactly as RFC 0093 §2 specifies.
///
/// This supersedes `SecureStorage.swift`'s original design of one Keychain
/// item per stored value. RFC 0093 §1 names `@capacitor-community/sqlite`
/// as the intended engine, but that plugin is unusable as designed here: its
/// entire API is JS-facing (`window.Capacitor`), and this shell strips
/// Capacitor's bridge from the WebView whenever it shows remote content —
/// see `MainViewController.swift`'s "Bridge isolation" doc comment. Instead
/// this links the same underlying native SQLCipher library that plugin
/// itself depends on (`SQLCipher.swift`, the official Zetetic SPM package)
/// directly, bypassing the plugin wrapper entirely.
///
/// The Keychain now holds exactly one item — the database's own encryption
/// key, under a service string (`dbKeyService`) distinct from
/// `SecureStorage.swift`'s `service`, so a plugin cannot reach it through
/// the public `pluginId`/`key` namespace. `SecureStorage.swift`'s own
/// per-item Keychain machinery stays in the file (and in
/// `BridgeMessageHandler`'s dispatch, effectively dead code once this file
/// is wired in) as the source of the `activeContext()`/`makeAccessControl()`
/// primitives this file reuses — see those declarations' own doc comments
/// for why they're not `private`.
///
/// A behavioral difference from `SecureStorage.swift`, stated here rather
/// than glossed over: that file only gates *reads* (`remove`/`keys` need no
/// authentication, since deleting or enumerating Keychain items by
/// attribute never decrypts their value). Here, every operation —
/// including `remove`, `keys`, and `clear` — needs the database open and
/// therefore needs the Keychain-held key, which is release-gated by
/// presence. There is no cryptographic operation on a SQLCipher-encrypted
/// file that can skip decryption; the entire file, including its B-tree
/// index pages, is unreadable without the key. This still satisfies RFC
/// 0093 §2's actual requirement (release/use of the key is gated) — it is a
/// difference in *how much* each op needs the key, not whether the gate
/// holds.
enum SecureDatabase {
    /// `Result`'s `Failure` must conform to `Error`; a `[String: Any]`
    /// bridge-response dictionary does not and should not (it is wire
    /// data, not a Swift error type), so internal helpers below return this
    /// instead.
    private enum KeyedResult<Success> {
        case success(Success)
        case failure([String: Any])
    }

    private static let dbKeyService = "fs.sovereign.mobile.secureStorage.dbkey"
    private static let dbKeyAccount = "device-only-database-key"
    private static let databaseFileName = "sovereign-secure.sqlite3"

    /// Guards `sharedDatabase`/`openedWithContext` against concurrent
    /// `handle()` calls racing on `DispatchQueue.global`, which — unlike a
    /// serial queue — offers no ordering guarantee. Unlike
    /// `SecureStorage.swift`'s equivalent (and unguarded) cache of
    /// `sharedContext`, an unguarded race here could open two independent
    /// connections to the same file and leak or clobber one, not just
    /// trigger a redundant prompt — worth the extra lock this file's sibling
    /// doesn't bother with.
    private static let lock = NSLock()
    private static var sharedDatabase: OpaquePointer?
    private static var openedWithContext: LAContext?
    private static let sqliteTransient = unsafeBitCast(-1, to: sqlite3_destructor_type.self)

    private static func fileURL() throws -> URL {
        guard let supportDir = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
        else {
            throw CocoaError(.fileNoSuchFile)
        }
        if !FileManager.default.fileExists(atPath: supportDir.path) {
            try FileManager.default.createDirectory(at: supportDir, withIntermediateDirectories: true)
        }
        return supportDir.appendingPathComponent(databaseFileName)
    }

    private static func generateAndStoreDatabaseKey() -> KeyedResult<Data> {
        guard let accessControl = SecureStorage.makeAccessControl() else {
            return .failure(["status": "failed", "error": "could not create access control"])
        }
        var keyBytes = [UInt8](repeating: 0, count: 32)
        guard SecRandomCopyBytes(kSecRandomDefault, keyBytes.count, &keyBytes) == errSecSuccess else {
            return .failure(["status": "failed", "error": "could not generate database key"])
        }
        let keyData = Data(keyBytes)
        let addQuery: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: dbKeyService,
            kSecAttrAccount as String: dbKeyAccount,
            kSecValueData as String: keyData,
            kSecAttrAccessControl as String: accessControl,
        ]
        let status = SecItemAdd(addQuery as CFDictionary, nil)
        guard status == errSecSuccess else {
            return .failure(["status": "failed", "error": "Keychain write failed (\(status))"])
        }
        return .success(keyData)
    }

    /// Reads the existing database key, or generates and stores one on
    /// first use. Generation itself is not gated by the prompt (matching
    /// `SecureStorage.swift`'s `set` — writing a new access-controlled item
    /// needs no live authentication), so a fresh install only ever prompts
    /// on the first *read*.
    private static func getOrCreateDatabaseKey(context: LAContext) -> KeyedResult<Data> {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: dbKeyService,
            kSecAttrAccount as String: dbKeyAccount,
            kSecReturnData as String: true,
            kSecUseAuthenticationContext as String: context,
        ]
        var item: CFTypeRef?
        let status = SecItemCopyMatching(query as CFDictionary, &item)
        switch status {
        case errSecSuccess:
            guard let data = item as? Data else {
                return .failure(["status": "failed", "error": "stored database key could not be decoded"])
            }
            return .success(data)
        case errSecItemNotFound:
            return generateAndStoreDatabaseKey()
        case errSecUserCanceled, errSecAuthFailed:
            return .failure(["status": "dismissed"])
        default:
            return .failure(["status": "failed", "error": "Keychain read failed (\(status))"])
        }
    }

    /// Opens (creating if needed) the SQLCipher database, applies the raw
    /// 256-bit key, and ensures the `kv` schema exists. The key is applied
    /// as a raw hex literal (`PRAGMA key = "x'...'"`), not via
    /// `sqlite3_key()`'s passphrase path — the latter runs the value
    /// through PBKDF2 as if it were a low-entropy human passphrase, which
    /// is both pointless (this key is already 256 bits of `SecRandomCopyBytes`
    /// output, nothing to strengthen) and slow (SQLCipher's default is
    /// 256,000 iterations) on every single open. The hex-literal form skips
    /// key derivation entirely and uses the bytes directly, matching what
    /// RFC 0093 §2 actually describes storing.
    private static func openDatabase(context: LAContext) -> KeyedResult<OpaquePointer> {
        let keyData: Data
        switch getOrCreateDatabaseKey(context: context) {
        case .failure(let error):
            return .failure(error)
        case .success(let data):
            keyData = data
        }

        let url: URL
        do {
            url = try fileURL()
        } catch {
            return .failure(["status": "failed", "error": "could not resolve database location"])
        }

        var maybeDb: OpaquePointer?
        let openStatus = sqlite3_open_v2(
            url.path,
            &maybeDb,
            SQLITE_OPEN_READWRITE | SQLITE_OPEN_CREATE | SQLITE_OPEN_FULLMUTEX,
            nil
        )
        guard openStatus == SQLITE_OK, let db = maybeDb else {
            if let maybeDb {
                sqlite3_close(maybeDb)
            }
            return .failure(["status": "failed", "error": "could not open database (\(openStatus))"])
        }

        // Never let this file (or its rollback journal) leave the device
        // via iCloud/iTunes backup — the whole point of RFC 0093's
        // device-only tier is that this data has no copy anywhere else.
        // The Keychain-held key is already excluded by
        // `kSecAttrAccessibleWhenUnlockedThisDeviceOnly`; the file needs
        // its own, separate opt-out.
        var excludedURL = url
        var resourceValues = URLResourceValues()
        resourceValues.isExcludedFromBackup = true
        try? excludedURL.setResourceValues(resourceValues)

        let hexKey = keyData.map { String(format: "%02x", $0) }.joined()
        guard sqlite3_exec(db, "PRAGMA key = \"x'\(hexKey)'\";", nil, nil, nil) == SQLITE_OK else {
            sqlite3_close(db)
            return .failure(["status": "failed", "error": "could not apply database key"])
        }

        // PRAGMA key never validates anything by itself — an incorrect key
        // only surfaces once something actually reads the encrypted pages.
        guard sqlite3_exec(db, "SELECT count(*) FROM sqlite_master;", nil, nil, nil) == SQLITE_OK else {
            sqlite3_close(db)
            return .failure([
                "status": "failed",
                "error": "database key verification failed — data may be corrupt or from a different key",
            ])
        }

        let schemaSQL = """
            CREATE TABLE IF NOT EXISTS kv (
                plugin_id TEXT NOT NULL,
                key TEXT NOT NULL,
                value TEXT NOT NULL,
                PRIMARY KEY (plugin_id, key)
            );
            """
        guard sqlite3_exec(db, schemaSQL, nil, nil, nil) == SQLITE_OK else {
            sqlite3_close(db)
            return .failure(["status": "failed", "error": "could not create schema"])
        }

        return .success(db)
    }

    /// Runs `operation` against an open, keyed database connection — the
    /// cached one if `SecureStorage.activeContext()`'s session is still the
    /// one this connection was opened with, otherwise a freshly (re-)opened
    /// one, which is what makes this share `SecureStorage.swift`'s own
    /// re-lock window rather than keeping an independent timer.
    private static func withDatabase(operation: (OpaquePointer) -> [String: Any]) -> [String: Any] {
        guard SecureStorage.canUseDeviceAuth() else {
            return ["status": "unavailable", "capability": "secureStorage"]
        }
        let context = SecureStorage.activeContext()

        lock.lock()
        defer { lock.unlock() }

        if let db = sharedDatabase, openedWithContext === context {
            return operation(db)
        }
        if let staleDatabase = sharedDatabase {
            sqlite3_close(staleDatabase)
            sharedDatabase = nil
            openedWithContext = nil
        }
        switch openDatabase(context: context) {
        case .success(let db):
            sharedDatabase = db
            openedWithContext = context
            return operation(db)
        case .failure(let error):
            return error
        }
    }

    /// Closes the cached connection so the next call re-derives the key
    /// from Keychain (and thus re-prompts, subject to
    /// `SecureStorage.activeContext()`'s own reuse window). Not yet called
    /// from anywhere — see `SecureStorage.invalidateSession()`'s identical
    /// note; a real re-lock-on-background hook should call both together.
    static func invalidateSession() {
        lock.lock()
        defer { lock.unlock() }
        if let db = sharedDatabase {
            sqlite3_close(db)
        }
        sharedDatabase = nil
        openedWithContext = nil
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
                    result = withDatabase { db in get(db: db, pluginId: pluginId, key: key) }
                } else {
                    result = ["status": "failed", "error": "missing required \"key\" field"]
                }
            case "set":
                if let key = payload["key"] as? String {
                    result = withDatabase { db in set(db: db, pluginId: pluginId, key: key, value: payload["value"]) }
                } else {
                    result = ["status": "failed", "error": "missing required \"key\" field"]
                }
            case "remove":
                if let key = payload["key"] as? String {
                    result = withDatabase { db in remove(db: db, pluginId: pluginId, key: key) }
                } else {
                    result = ["status": "failed", "error": "missing required \"key\" field"]
                }
            case "keys":
                result = withDatabase { db in listKeys(db: db, pluginId: pluginId) }
            case "clear":
                result = withDatabase { db in clear(db: db, pluginId: pluginId) }
            default:
                result = ["status": "failed", "error": "unknown op \"\(op)\""]
            }
            DispatchQueue.main.async {
                completion(result)
            }
        }
    }

    private static func get(db: OpaquePointer, pluginId: String, key: String) -> [String: Any] {
        var statement: OpaquePointer?
        defer { sqlite3_finalize(statement) }
        guard sqlite3_prepare_v2(db, "SELECT value FROM kv WHERE plugin_id = ? AND key = ?;", -1, &statement, nil) == SQLITE_OK
        else {
            return ["status": "failed", "error": "query preparation failed"]
        }
        sqlite3_bind_text(statement, 1, pluginId, -1, sqliteTransient)
        sqlite3_bind_text(statement, 2, key, -1, sqliteTransient)

        guard sqlite3_step(statement) == SQLITE_ROW, let text = sqlite3_column_text(statement, 0) else {
            return ["status": "ok", "value": NSNull()]
        }
        let json = String(cString: text)
        guard let data = json.data(using: .utf8),
            let value = try? JSONSerialization.jsonObject(with: data, options: [.fragmentsAllowed])
        else {
            return ["status": "failed", "error": "stored value could not be decoded"]
        }
        return ["status": "ok", "value": value]
    }

    private static func set(db: OpaquePointer, pluginId: String, key: String, value: Any?) -> [String: Any] {
        let jsonValue: Any = value ?? NSNull()
        guard let data = try? JSONSerialization.data(withJSONObject: jsonValue, options: [.fragmentsAllowed]),
            let json = String(data: data, encoding: .utf8)
        else {
            return ["status": "failed", "error": "value could not be encoded"]
        }

        var statement: OpaquePointer?
        defer { sqlite3_finalize(statement) }
        let sql = """
            INSERT INTO kv (plugin_id, key, value) VALUES (?, ?, ?)
            ON CONFLICT(plugin_id, key) DO UPDATE SET value = excluded.value;
            """
        guard sqlite3_prepare_v2(db, sql, -1, &statement, nil) == SQLITE_OK else {
            return ["status": "failed", "error": "query preparation failed"]
        }
        sqlite3_bind_text(statement, 1, pluginId, -1, sqliteTransient)
        sqlite3_bind_text(statement, 2, key, -1, sqliteTransient)
        sqlite3_bind_text(statement, 3, json, -1, sqliteTransient)
        guard sqlite3_step(statement) == SQLITE_DONE else {
            return ["status": "failed", "error": "write failed"]
        }
        return ["status": "ok", "value": NSNull()]
    }

    private static func remove(db: OpaquePointer, pluginId: String, key: String) -> [String: Any] {
        var statement: OpaquePointer?
        defer { sqlite3_finalize(statement) }
        guard sqlite3_prepare_v2(db, "DELETE FROM kv WHERE plugin_id = ? AND key = ?;", -1, &statement, nil) == SQLITE_OK
        else {
            return ["status": "failed", "error": "query preparation failed"]
        }
        sqlite3_bind_text(statement, 1, pluginId, -1, sqliteTransient)
        sqlite3_bind_text(statement, 2, key, -1, sqliteTransient)
        guard sqlite3_step(statement) == SQLITE_DONE else {
            return ["status": "failed", "error": "delete failed"]
        }
        return ["status": "ok", "value": NSNull()]
    }

    private static func listKeys(db: OpaquePointer, pluginId: String) -> [String: Any] {
        var statement: OpaquePointer?
        defer { sqlite3_finalize(statement) }
        guard sqlite3_prepare_v2(db, "SELECT key FROM kv WHERE plugin_id = ?;", -1, &statement, nil) == SQLITE_OK else {
            return ["status": "failed", "error": "query preparation failed"]
        }
        sqlite3_bind_text(statement, 1, pluginId, -1, sqliteTransient)
        var keys: [String] = []
        while sqlite3_step(statement) == SQLITE_ROW {
            if let text = sqlite3_column_text(statement, 0) {
                keys.append(String(cString: text))
            }
        }
        return ["status": "ok", "value": keys]
    }

    private static func clear(db: OpaquePointer, pluginId: String) -> [String: Any] {
        var statement: OpaquePointer?
        defer { sqlite3_finalize(statement) }
        guard sqlite3_prepare_v2(db, "DELETE FROM kv WHERE plugin_id = ?;", -1, &statement, nil) == SQLITE_OK else {
            return ["status": "failed", "error": "query preparation failed"]
        }
        sqlite3_bind_text(statement, 1, pluginId, -1, sqliteTransient)
        guard sqlite3_step(statement) == SQLITE_DONE else {
            return ["status": "failed", "error": "clear failed"]
        }
        return ["status": "ok", "value": NSNull()]
    }
}
