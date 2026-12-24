import Foundation
import SQLite3

private let SQLITE_TRANSIENT = unsafeBitCast(-1, to: sqlite3_destructor_type.self)

/// Minimal SQLite persistence: one table per entity, each row an id plus the entity as JSON.
/// The data set is small (thousands of rows), so the repository keeps everything in memory and
/// writes through here inside transactions.
///
/// The file lives in Application Support/PaisaLens, a directory with NSFileProtectionComplete and
/// excluded from iCloud / iTunes backup, so the -wal and -shm files are covered too.
final class SQLiteStore {
    private var db: OpaquePointer?
    let url: URL

    static let tables = ["txn", "record", "review", "unparsed", "kv"]

    init(url: URL) throws {
        self.url = url
        // SQLITE_OPEN_FILEPROTECTION_COMPLETE (0x00100000): iOS-only flag, unreadable while the phone is locked.
        let flags = SQLITE_OPEN_READWRITE | SQLITE_OPEN_CREATE | SQLITE_OPEN_FULLMUTEX | 0x0010_0000
        if sqlite3_open_v2(url.path, &db, flags, nil) != SQLITE_OK {
            let msg = String(cString: sqlite3_errmsg(db))
            sqlite3_close(db); db = nil
            throw NSError(domain: "SQLite", code: 1, userInfo: [NSLocalizedDescriptionKey: msg])
        }
        try exec("PRAGMA journal_mode=WAL")
        try exec("PRAGMA secure_delete=ON")
        for t in Self.tables where t != "kv" {
            try exec("CREATE TABLE IF NOT EXISTS \(t) (id INTEGER PRIMARY KEY, json BLOB NOT NULL)")
        }
        try exec("CREATE TABLE IF NOT EXISTS kv (k TEXT PRIMARY KEY, v BLOB NOT NULL)")
    }

    deinit { close() }

    func close() {
        if let db { sqlite3_close_v2(db) }
        db = nil
    }

    func exec(_ sql: String) throws {
        var err: UnsafeMutablePointer<CChar>?
        if sqlite3_exec(db, sql, nil, nil, &err) != SQLITE_OK {
            let msg = err.map { String(cString: $0) } ?? "sqlite error"
            sqlite3_free(err)
            throw NSError(domain: "SQLite", code: 2, userInfo: [NSLocalizedDescriptionKey: msg])
        }
    }

    func transaction(_ body: () throws -> Void) throws {
        try exec("BEGIN IMMEDIATE")
        do { try body(); try exec("COMMIT") } catch { try? exec("ROLLBACK"); throw error }
    }

    private func prepare(_ sql: String) throws -> OpaquePointer {
        var st: OpaquePointer?
        guard sqlite3_prepare_v2(db, sql, -1, &st, nil) == SQLITE_OK, let st else {
            throw NSError(domain: "SQLite", code: 3, userInfo: [NSLocalizedDescriptionKey: String(cString: sqlite3_errmsg(db))])
        }
        return st
    }

    private func step(_ st: OpaquePointer) throws {
        let rc = sqlite3_step(st)
        if rc != SQLITE_DONE && rc != SQLITE_ROW {
            throw NSError(domain: "SQLite", code: Int(rc), userInfo: [NSLocalizedDescriptionKey: String(cString: sqlite3_errmsg(db))])
        }
    }

    private static let enc: JSONEncoder = { let e = JSONEncoder(); e.outputFormatting = [.sortedKeys]; return e }()
    private static let dec = JSONDecoder()

    func put<T: Encodable>(_ table: String, id: Int64, _ value: T) throws {
        let data = try Self.enc.encode(value)
        let st = try prepare("INSERT OR REPLACE INTO \(table) (id, json) VALUES (?, ?)")
        defer { sqlite3_finalize(st) }
        sqlite3_bind_int64(st, 1, id)
        _ = data.withUnsafeBytes { sqlite3_bind_blob(st, 2, $0.baseAddress, Int32(data.count), SQLITE_TRANSIENT) }
        try step(st)
    }

    func delete(_ table: String, id: Int64) throws {
        let st = try prepare("DELETE FROM \(table) WHERE id = ?")
        defer { sqlite3_finalize(st) }
        sqlite3_bind_int64(st, 1, id)
        try step(st)
    }

    func all<T: Decodable>(_ table: String, as: T.Type) throws -> [T] {
        let st = try prepare("SELECT json FROM \(table) ORDER BY id")
        defer { sqlite3_finalize(st) }
        var out: [T] = []
        while sqlite3_step(st) == SQLITE_ROW {
            let n = Int(sqlite3_column_bytes(st, 0))
            guard let p = sqlite3_column_blob(st, 0) else { continue }
            out.append(try Self.dec.decode(T.self, from: Data(bytes: p, count: n)))
        }
        return out
    }

    func setValue<T: Encodable>(_ key: String, _ value: T) throws {
        let data = try Self.enc.encode(value)
        let st = try prepare("INSERT OR REPLACE INTO kv (k, v) VALUES (?, ?)")
        defer { sqlite3_finalize(st) }
        sqlite3_bind_text(st, 1, key, -1, SQLITE_TRANSIENT)
        _ = data.withUnsafeBytes { sqlite3_bind_blob(st, 2, $0.baseAddress, Int32(data.count), SQLITE_TRANSIENT) }
        try step(st)
    }

    func value<T: Decodable>(_ key: String, as: T.Type) throws -> T? {
        let st = try prepare("SELECT v FROM kv WHERE k = ?")
        defer { sqlite3_finalize(st) }
        sqlite3_bind_text(st, 1, key, -1, SQLITE_TRANSIENT)
        guard sqlite3_step(st) == SQLITE_ROW, let p = sqlite3_column_blob(st, 0) else { return nil }
        return try Self.dec.decode(T.self, from: Data(bytes: p, count: Int(sqlite3_column_bytes(st, 0))))
    }

    func clearAll() throws {
        try transaction { for t in Self.tables { try exec("DELETE FROM \(t)") } }
        try exec("VACUUM")
    }
}

/// Where data lives on disk, with iOS Data Protection and backup exclusion applied.
enum Storage {
    /// Application Support/PaisaLens: the database. NSFileProtectionComplete.
    static func dataDirectory(base: URL? = nil) throws -> URL {
        let root = try base ?? FileManager.default.url(for: .applicationSupportDirectory, in: .userDomainMask, appropriateFor: nil, create: true)
        return try protectedDir(root.appendingPathComponent("PaisaLens", isDirectory: true), protection: .complete)
    }

    /// Application Support/PaisaLensSpool: messages captured by the Shortcut while the phone was locked.
    /// completeUnlessOpen lets new files be created while locked; they can't be read until unlock.
    static func spoolDirectory(base: URL? = nil) throws -> URL {
        let root = try base ?? FileManager.default.url(for: .applicationSupportDirectory, in: .userDomainMask, appropriateFor: nil, create: true)
        return try protectedDir(root.appendingPathComponent("PaisaLensSpool", isDirectory: true), protection: .completeUnlessOpen)
    }

    @discardableResult
    static func protectedDir(_ dir: URL, protection: FileProtectionType) throws -> URL {
        let fm = FileManager.default
        if !fm.fileExists(atPath: dir.path) {
            try fm.createDirectory(at: dir, withIntermediateDirectories: true, attributes: [.protectionKey: protection])
        }
        try? fm.setAttributes([.protectionKey: protection], ofItemAtPath: dir.path)
        var u = dir
        var rv = URLResourceValues(); rv.isExcludedFromBackup = true
        try u.setResourceValues(rv)
        return dir
    }

    /// Applies protection to the database and its WAL/SHM side files.
    static func protectFiles(in dir: URL, _ protection: FileProtectionType) {
        let fm = FileManager.default
        for f in (try? fm.contentsOfDirectory(at: dir, includingPropertiesForKeys: nil)) ?? [] {
            try? fm.setAttributes([.protectionKey: protection], ofItemAtPath: f.path)
        }
    }
}
