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

    /// Every table, cleared by `clearAll`. All but the column tables are (id, json) tables.
    static let tables = ["txn", "record", "review", "unparsed", "kv", "card_events", "dismissals", "deleted_hashes", "accounts", "self_ids",
                         "reconciliations", "statement_imports", "ai_records", "merchant_aliases", "merge_reasons"]
    private static let columnTables: Set<String> = ["kv", "card_events", "dismissals", "deleted_hashes", "accounts", "self_ids",
                                                    "reconciliations", "statement_imports", "ai_records", "merchant_aliases", "merge_reasons"]

    /// PRAGMA user_version. 0: the original tables. 1: + card_events (money-assistant spec).
    /// 2: + dismissals, deleted_hashes (dismiss-delete spec). 3: + accounts, self_ids (my-accounts spec).
    /// 4: + reconciliations, statement_imports (reconciliation spec). 5: + ai_records (on-device AI spec).
    /// 6: + merchant_aliases (smarter-duplicates spec). 7: + merge_reasons (explain-transaction spec).
    static let schemaVersion: Int32 = 7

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
        for t in Self.tables where !Self.columnTables.contains(t) {
            try exec("CREATE TABLE IF NOT EXISTS \(t) (id INTEGER PRIMARY KEY, json BLOB NOT NULL)")
        }
        try exec("CREATE TABLE IF NOT EXISTS kv (k TEXT PRIMARY KEY, v BLOB NOT NULL)")
        try migrate()
    }

    /// In-place, additive migrations. Existing rows are never touched.
    private func migrate() throws {
        let v = try userVersion()
        if v >= Self.schemaVersion { return }
        try transaction {
            if v < 1 {
                try exec("""
                    CREATE TABLE IF NOT EXISTS card_events (
                        id INTEGER PRIMARY KEY NOT NULL,
                        cardLast4 TEXT NOT NULL,
                        issuer TEXT NOT NULL,
                        type TEXT NOT NULL,
                        amountPaise INTEGER NOT NULL,
                        minDuePaise INTEGER,
                        dueDate INTEGER,
                        timestamp INTEGER NOT NULL,
                        rawHash TEXT NOT NULL)
                    """)
                try exec("CREATE UNIQUE INDEX IF NOT EXISTS index_card_events_rawHash ON card_events (rawHash)")
            }
            if v < 2 {
                try exec("""
                    CREATE TABLE IF NOT EXISTS dismissals (
                        "key" TEXT PRIMARY KEY NOT NULL,
                        kind TEXT NOT NULL,
                        untilEpochDay INTEGER,
                        createdAt INTEGER NOT NULL)
                    """)
                try exec("CREATE TABLE IF NOT EXISTS deleted_hashes (rawHash TEXT PRIMARY KEY NOT NULL, deletedAt INTEGER NOT NULL)")
            }
            if v < 3 {
                try exec("""
                    CREATE TABLE IF NOT EXISTS accounts (
                        "key" TEXT PRIMARY KEY NOT NULL,
                        last4 TEXT NOT NULL,
                        bank TEXT,
                        type TEXT,
                        nickname TEXT,
                        mine INTEGER NOT NULL DEFAULT 1,
                        linkedTo TEXT,
                        manual INTEGER NOT NULL DEFAULT 0,
                        createdAt INTEGER NOT NULL)
                    """)
                try exec("CREATE TABLE IF NOT EXISTS self_ids (value TEXT PRIMARY KEY NOT NULL, kind TEXT NOT NULL, createdAt INTEGER NOT NULL)")
            }
            if v < 4 {
                try exec("""
                    CREATE TABLE IF NOT EXISTS reconciliations (
                        accountKey TEXT NOT NULL,
                        throughDay INTEGER NOT NULL,
                        closingPaise INTEGER,
                        createdAt INTEGER NOT NULL,
                        PRIMARY KEY(accountKey, throughDay))
                    """)
                try exec("""
                    CREATE TABLE IF NOT EXISTS statement_imports (
                        id INTEGER PRIMARY KEY,
                        accountKey TEXT,
                        fileName TEXT,
                        fromDay INTEGER,
                        toDay INTEGER,
                        openingPaise INTEGER,
                        closingPaise INTEGER,
                        "rows" INTEGER,
                        skipped INTEGER,
                        skippedText TEXT,
                        importedAt INTEGER NOT NULL)
                    """)
            }
            if v < 5 {
                try exec("CREATE TABLE IF NOT EXISTS ai_records (rawHash TEXT PRIMARY KEY NOT NULL, createdAt INTEGER NOT NULL)")
            }
            if v < 6 {
                try exec("""
                    CREATE TABLE IF NOT EXISTS merchant_aliases (
                        a TEXT NOT NULL,
                        b TEXT NOT NULL,
                        createdAt INTEGER NOT NULL,
                        same INTEGER NOT NULL DEFAULT 1,
                        amountPaise INTEGER NOT NULL DEFAULT 0,
                        day INTEGER NOT NULL DEFAULT 0,
                        PRIMARY KEY(a, b))
                    """)
            }
            if v < 7 {
                try exec("""
                    CREATE TABLE IF NOT EXISTS merge_reasons (
                        rawHash TEXT PRIMARY KEY NOT NULL,
                        withHash TEXT,
                        code TEXT NOT NULL,
                        createdAt INTEGER NOT NULL)
                    """)
            }
            try exec("PRAGMA user_version = \(Self.schemaVersion)")
        }
    }

    func userVersion() throws -> Int32 {
        let st = try prepare("PRAGMA user_version")
        defer { sqlite3_finalize(st) }
        return sqlite3_step(st) == SQLITE_ROW ? sqlite3_column_int(st, 0) : 0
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

    // MARK: card_events

    func putCardEvent(_ e: CardEvent) throws {
        let st = try prepare("INSERT OR REPLACE INTO card_events (id, cardLast4, issuer, type, amountPaise, minDuePaise, dueDate, timestamp, rawHash) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)")
        defer { sqlite3_finalize(st) }
        sqlite3_bind_int64(st, 1, e.id)
        sqlite3_bind_text(st, 2, e.cardLast4, -1, SQLITE_TRANSIENT)
        sqlite3_bind_text(st, 3, e.issuer, -1, SQLITE_TRANSIENT)
        sqlite3_bind_text(st, 4, e.type.rawValue, -1, SQLITE_TRANSIENT)
        sqlite3_bind_int64(st, 5, e.amountPaise)
        if let m = e.minDuePaise { sqlite3_bind_int64(st, 6, m) } else { sqlite3_bind_null(st, 6) }
        if let d = e.dueDate { sqlite3_bind_int64(st, 7, d) } else { sqlite3_bind_null(st, 7) }
        sqlite3_bind_int64(st, 8, e.timestamp)
        sqlite3_bind_text(st, 9, e.rawHash, -1, SQLITE_TRANSIENT)
        try step(st)
    }

    func allCardEvents() throws -> [CardEvent] {
        let st = try prepare("SELECT id, cardLast4, issuer, type, amountPaise, minDuePaise, dueDate, timestamp, rawHash FROM card_events ORDER BY id")
        defer { sqlite3_finalize(st) }
        func text(_ i: Int32) -> String { sqlite3_column_text(st, i).map { String(cString: $0) } ?? "" }
        func opt(_ i: Int32) -> Int64? { sqlite3_column_type(st, i) == SQLITE_NULL ? nil : sqlite3_column_int64(st, i) }
        var out: [CardEvent] = []
        while sqlite3_step(st) == SQLITE_ROW {
            // A type from a newer app version is skipped, not fatal.
            guard let type = CardEventType(rawValue: text(3)) else { continue }
            out.append(CardEvent(id: sqlite3_column_int64(st, 0), cardLast4: text(1), issuer: text(2), type: type,
                                 amountPaise: sqlite3_column_int64(st, 4), minDuePaise: opt(5), dueDate: opt(6),
                                 timestamp: sqlite3_column_int64(st, 7), rawHash: text(8)))
        }
        return out
    }

    // MARK: dismissals, deleted_hashes

    func putDismissal(_ d: Dismissal) throws {
        let st = try prepare("INSERT OR REPLACE INTO dismissals (\"key\", kind, untilEpochDay, createdAt) VALUES (?, ?, ?, ?)")
        defer { sqlite3_finalize(st) }
        sqlite3_bind_text(st, 1, d.key, -1, SQLITE_TRANSIENT)
        sqlite3_bind_text(st, 2, d.kind.rawValue, -1, SQLITE_TRANSIENT)
        if let u = d.untilEpochDay { sqlite3_bind_int64(st, 3, u) } else { sqlite3_bind_null(st, 3) }
        sqlite3_bind_int64(st, 4, d.createdAt)
        try step(st)
    }

    func deleteDismissal(_ key: String) throws {
        let st = try prepare("DELETE FROM dismissals WHERE \"key\" = ?")
        defer { sqlite3_finalize(st) }
        sqlite3_bind_text(st, 1, key, -1, SQLITE_TRANSIENT)
        try step(st)
    }

    func allDismissals() throws -> [Dismissal] {
        let st = try prepare("SELECT \"key\", kind, untilEpochDay, createdAt FROM dismissals ORDER BY createdAt, \"key\"")
        defer { sqlite3_finalize(st) }
        var out: [Dismissal] = []
        while sqlite3_step(st) == SQLITE_ROW {
            let key = sqlite3_column_text(st, 0).map { String(cString: $0) } ?? ""
            // A kind from a newer app version is skipped, not fatal.
            guard let kind = DismissalKind(rawValue: sqlite3_column_text(st, 1).map { String(cString: $0) } ?? "") else { continue }
            let until: Int64? = sqlite3_column_type(st, 2) == SQLITE_NULL ? nil : sqlite3_column_int64(st, 2)
            out.append(Dismissal(key: key, kind: kind, untilEpochDay: until, createdAt: sqlite3_column_int64(st, 3)))
        }
        return out
    }

    func putDeletedHash(_ hash: String, deletedAt: Int64) throws {
        let st = try prepare("INSERT OR REPLACE INTO deleted_hashes (rawHash, deletedAt) VALUES (?, ?)")
        defer { sqlite3_finalize(st) }
        sqlite3_bind_text(st, 1, hash, -1, SQLITE_TRANSIENT)
        sqlite3_bind_int64(st, 2, deletedAt)
        try step(st)
    }

    func deleteDeletedHash(_ hash: String) throws {
        let st = try prepare("DELETE FROM deleted_hashes WHERE rawHash = ?")
        defer { sqlite3_finalize(st) }
        sqlite3_bind_text(st, 1, hash, -1, SQLITE_TRANSIENT)
        try step(st)
    }

    func allDeletedHashes() throws -> [String: Int64] {
        let st = try prepare("SELECT rawHash, deletedAt FROM deleted_hashes")
        defer { sqlite3_finalize(st) }
        var out: [String: Int64] = [:]
        while sqlite3_step(st) == SQLITE_ROW {
            if let h = sqlite3_column_text(st, 0) { out[String(cString: h)] = sqlite3_column_int64(st, 1) }
        }
        return out
    }

    // MARK: accounts, self_ids

    private func bindText(_ st: OpaquePointer, _ i: Int32, _ v: String?) {
        if let v { sqlite3_bind_text(st, i, v, -1, SQLITE_TRANSIENT) } else { sqlite3_bind_null(st, i) }
    }

    func putAccount(_ a: AccountRow) throws {
        let st = try prepare("INSERT OR REPLACE INTO accounts (\"key\", last4, bank, type, nickname, mine, linkedTo, manual, createdAt) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)")
        defer { sqlite3_finalize(st) }
        bindText(st, 1, a.key)
        bindText(st, 2, a.last4)
        bindText(st, 3, a.bank)
        bindText(st, 4, a.type?.rawValue)
        bindText(st, 5, a.nickname)
        sqlite3_bind_int(st, 6, a.mine ? 1 : 0)
        bindText(st, 7, a.linkedTo)
        sqlite3_bind_int(st, 8, a.manual ? 1 : 0)
        sqlite3_bind_int64(st, 9, a.createdAt)
        try step(st)
    }

    func deleteAccount(_ key: String) throws {
        let st = try prepare("DELETE FROM accounts WHERE \"key\" = ?")
        defer { sqlite3_finalize(st) }
        bindText(st, 1, key)
        try step(st)
    }

    func allAccounts() throws -> [AccountRow] {
        let st = try prepare("SELECT \"key\", last4, bank, type, nickname, mine, linkedTo, manual, createdAt FROM accounts ORDER BY createdAt, \"key\"")
        defer { sqlite3_finalize(st) }
        func text(_ i: Int32) -> String? { sqlite3_column_type(st, i) == SQLITE_NULL ? nil : sqlite3_column_text(st, i).map { String(cString: $0) } }
        var out: [AccountRow] = []
        while sqlite3_step(st) == SQLITE_ROW {
            guard let key = text(0), let l4 = text(1) else { continue }
            // A type from a newer app version reads as "not set" (the guess), not fatal.
            out.append(AccountRow(key: key, last4: l4, bank: text(2), type: text(3).flatMap(AccountType.init(rawValue:)), nickname: text(4),
                                  mine: sqlite3_column_int(st, 5) != 0, linkedTo: text(6), manual: sqlite3_column_int(st, 7) != 0,
                                  createdAt: sqlite3_column_int64(st, 8)))
        }
        return out
    }

    func putSelfId(_ x: SelfId) throws {
        let st = try prepare("INSERT OR REPLACE INTO self_ids (value, kind, createdAt) VALUES (?, ?, ?)")
        defer { sqlite3_finalize(st) }
        bindText(st, 1, x.value)
        bindText(st, 2, x.kind.rawValue)
        sqlite3_bind_int64(st, 3, x.createdAt)
        try step(st)
    }

    func deleteSelfId(_ value: String) throws {
        let st = try prepare("DELETE FROM self_ids WHERE value = ?")
        defer { sqlite3_finalize(st) }
        bindText(st, 1, value)
        try step(st)
    }

    func allSelfIds() throws -> [SelfId] {
        let st = try prepare("SELECT value, kind, createdAt FROM self_ids ORDER BY createdAt, value")
        defer { sqlite3_finalize(st) }
        var out: [SelfId] = []
        while sqlite3_step(st) == SQLITE_ROW {
            let v = sqlite3_column_text(st, 0).map { String(cString: $0) } ?? ""
            guard !v.isEmpty, let k = SelfIdKind(rawValue: sqlite3_column_text(st, 1).map { String(cString: $0) } ?? "") else { continue }
            out.append(SelfId(value: v, kind: k, createdAt: sqlite3_column_int64(st, 2)))
        }
        return out
    }

    // MARK: reconciliations, statement_imports

    private func bindInt(_ st: OpaquePointer, _ i: Int32, _ v: Int64?) {
        if let v { sqlite3_bind_int64(st, i, v) } else { sqlite3_bind_null(st, i) }
    }

    func putReconciliation(_ r: Reconciliation) throws {
        let st = try prepare("INSERT OR REPLACE INTO reconciliations (accountKey, throughDay, closingPaise, createdAt) VALUES (?, ?, ?, ?)")
        defer { sqlite3_finalize(st) }
        bindText(st, 1, r.accountKey)
        sqlite3_bind_int64(st, 2, r.throughDay)
        bindInt(st, 3, r.closingPaise)
        sqlite3_bind_int64(st, 4, r.createdAt)
        try step(st)
    }

    func deleteReconciliation(accountKey: String, throughDay: Int64) throws {
        let st = try prepare("DELETE FROM reconciliations WHERE accountKey = ? AND throughDay = ?")
        defer { sqlite3_finalize(st) }
        bindText(st, 1, accountKey)
        sqlite3_bind_int64(st, 2, throughDay)
        try step(st)
    }

    func allReconciliations() throws -> [Reconciliation] {
        let st = try prepare("SELECT accountKey, throughDay, closingPaise, createdAt FROM reconciliations ORDER BY accountKey, throughDay")
        defer { sqlite3_finalize(st) }
        var out: [Reconciliation] = []
        while sqlite3_step(st) == SQLITE_ROW {
            guard let k = sqlite3_column_text(st, 0).map({ String(cString: $0) }) else { continue }
            out.append(Reconciliation(accountKey: k, throughDay: sqlite3_column_int64(st, 1),
                                      closingPaise: sqlite3_column_type(st, 2) == SQLITE_NULL ? nil : sqlite3_column_int64(st, 2),
                                      createdAt: sqlite3_column_int64(st, 3)))
        }
        return out
    }

    func putStatementImport(_ s: StatementImport) throws {
        let st = try prepare("INSERT OR REPLACE INTO statement_imports (id, accountKey, fileName, fromDay, toDay, openingPaise, closingPaise, \"rows\", skipped, skippedText, importedAt) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")
        defer { sqlite3_finalize(st) }
        sqlite3_bind_int64(st, 1, s.id)
        bindText(st, 2, s.accountKey)
        bindText(st, 3, s.fileName)
        bindInt(st, 4, s.fromDay)
        bindInt(st, 5, s.toDay)
        bindInt(st, 6, s.openingPaise)
        bindInt(st, 7, s.closingPaise)
        sqlite3_bind_int64(st, 8, Int64(s.rows))
        sqlite3_bind_int64(st, 9, Int64(s.skipped))
        bindText(st, 10, s.skippedText)
        sqlite3_bind_int64(st, 11, s.importedAt)
        try step(st)
    }

    func deleteStatementImport(_ id: Int64) throws {
        let st = try prepare("DELETE FROM statement_imports WHERE id = ?")
        defer { sqlite3_finalize(st) }
        sqlite3_bind_int64(st, 1, id)
        try step(st)
    }

    func allStatementImports() throws -> [StatementImport] {
        let st = try prepare("SELECT id, accountKey, fileName, fromDay, toDay, openingPaise, closingPaise, \"rows\", skipped, skippedText, importedAt FROM statement_imports ORDER BY id")
        defer { sqlite3_finalize(st) }
        func text(_ i: Int32) -> String? { sqlite3_column_type(st, i) == SQLITE_NULL ? nil : sqlite3_column_text(st, i).map { String(cString: $0) } }
        func int(_ i: Int32) -> Int64? { sqlite3_column_type(st, i) == SQLITE_NULL ? nil : sqlite3_column_int64(st, i) }
        var out: [StatementImport] = []
        while sqlite3_step(st) == SQLITE_ROW {
            out.append(StatementImport(id: sqlite3_column_int64(st, 0), accountKey: text(1), fileName: text(2) ?? "", fromDay: int(3), toDay: int(4),
                                       openingPaise: int(5), closingPaise: int(6), rows: Int(int(7) ?? 0), skipped: Int(int(8) ?? 0),
                                       skippedLines: StatementImport.lines(fromSkippedText: text(9)), importedAt: int(10) ?? 0))
        }
        return out
    }

    // MARK: ai_records

    func putAIRecord(_ hash: String, createdAt: Int64) throws {
        let st = try prepare("INSERT OR REPLACE INTO ai_records (rawHash, createdAt) VALUES (?, ?)")
        defer { sqlite3_finalize(st) }
        bindText(st, 1, hash)
        sqlite3_bind_int64(st, 2, createdAt)
        try step(st)
    }

    func deleteAIRecord(_ hash: String) throws {
        let st = try prepare("DELETE FROM ai_records WHERE rawHash = ?")
        defer { sqlite3_finalize(st) }
        bindText(st, 1, hash)
        try step(st)
    }

    func allAIRecords() throws -> [String: Int64] {
        let st = try prepare("SELECT rawHash, createdAt FROM ai_records")
        defer { sqlite3_finalize(st) }
        var out: [String: Int64] = [:]
        while sqlite3_step(st) == SQLITE_ROW {
            if let h = sqlite3_column_text(st, 0) { out[String(cString: h)] = sqlite3_column_int64(st, 1) }
        }
        return out
    }

    // MARK: merchant_aliases

    func putMerchantPair(_ p: MerchantPair) throws {
        let st = try prepare("INSERT OR REPLACE INTO merchant_aliases (a, b, createdAt, same, amountPaise, day) VALUES (?, ?, ?, ?, ?, ?)")
        defer { sqlite3_finalize(st) }
        bindText(st, 1, p.a)
        bindText(st, 2, p.b)
        sqlite3_bind_int64(st, 3, p.createdAt)
        sqlite3_bind_int(st, 4, p.same ? 1 : 0)
        sqlite3_bind_int64(st, 5, p.amountPaise)
        sqlite3_bind_int64(st, 6, p.day)
        try step(st)
    }

    // MARK: merge_reasons

    func putMergeReason(_ r: MergeReason) throws {
        let st = try prepare("INSERT OR REPLACE INTO merge_reasons (rawHash, withHash, code, createdAt) VALUES (?, ?, ?, ?)")
        defer { sqlite3_finalize(st) }
        bindText(st, 1, r.recordHash)
        bindText(st, 2, r.withHash)
        bindText(st, 3, r.code.rawValue)
        sqlite3_bind_int64(st, 4, r.createdAt)
        try step(st)
    }

    func deleteMergeReason(_ hash: String) throws {
        let st = try prepare("DELETE FROM merge_reasons WHERE rawHash = ?")
        defer { sqlite3_finalize(st) }
        bindText(st, 1, hash)
        try step(st)
    }

    func allMergeReasons() throws -> [MergeReason] {
        let st = try prepare("SELECT rawHash, withHash, code, createdAt FROM merge_reasons ORDER BY rawHash")
        defer { sqlite3_finalize(st) }
        func text(_ i: Int32) -> String? { sqlite3_column_type(st, i) == SQLITE_NULL ? nil : sqlite3_column_text(st, i).map { String(cString: $0) } }
        var out: [MergeReason] = []
        while sqlite3_step(st) == SQLITE_ROW {
            // A code from a newer app version is skipped, not fatal (the reason is worked out again).
            guard let h = text(0), let code = text(2).flatMap(Matcher.MergeCode.init(rawValue:)) else { continue }
            out.append(MergeReason(recordHash: h, withHash: text(1), code: code, createdAt: sqlite3_column_int64(st, 3)))
        }
        return out
    }

    func deleteMerchantPair(_ k: MerchantPair.Key) throws {
        let st = try prepare("DELETE FROM merchant_aliases WHERE a = ? AND b = ?")
        defer { sqlite3_finalize(st) }
        bindText(st, 1, k.a)
        bindText(st, 2, k.b)
        try step(st)
    }

    func allMerchantPairs() throws -> [MerchantPair] {
        let st = try prepare("SELECT a, b, createdAt, same, amountPaise, day FROM merchant_aliases ORDER BY a, b")
        defer { sqlite3_finalize(st) }
        var out: [MerchantPair] = []
        while sqlite3_step(st) == SQLITE_ROW {
            guard let a = sqlite3_column_text(st, 0).map({ String(cString: $0) }),
                  let b = sqlite3_column_text(st, 1).map({ String(cString: $0) }) else { continue }
            out.append(MerchantPair(a: a, b: b, createdAt: sqlite3_column_int64(st, 2), same: sqlite3_column_int(st, 3) != 0,
                                    amountPaise: sqlite3_column_int64(st, 4), day: sqlite3_column_int64(st, 5)))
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
