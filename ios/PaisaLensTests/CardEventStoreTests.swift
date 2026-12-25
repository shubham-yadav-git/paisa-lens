import XCTest
import SQLite3
@testable import PaisaLens

/// card_events: schema migration for existing databases, ingest paths, dedupe, backup, wipe.
@MainActor
final class CardEventStoreTests: XCTestCase {
    var dir: URL!

    override func setUp() async throws {
        dir = FileManager.default.temporaryDirectory.appendingPathComponent("pl-card-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    }

    override func tearDown() async throws { try? FileManager.default.removeItem(at: dir) }

    var dbURL: URL { dir.appendingPathComponent("db.sqlite") }

    let statementSms = "HDFC Bank Credit Card XX5678 Statement: Total Due Rs.18,240.50, Min Due Rs.920.00, Due Date 05/01/2027. Pay via NetBanking/UPI to avoid charges."
    let limitSms = "INR 1,234.00 spent on ICICI Bank Card XX4002 on 20-Oct-26 at IND*AMAZON. Avl Lmt: INR 98,765.43. To dispute, call 18002662/SMS BLOCK 4002 to 9215676766"
    let t0: Int64 = 1_766_570_400_000

    private func sql(_ db: OpaquePointer?, _ s: String) {
        XCTAssertEqual(sqlite3_exec(db, s, nil, nil, nil), SQLITE_OK, s)
    }

    private func columns(_ db: OpaquePointer?, _ table: String) -> [String] {
        var st: OpaquePointer?
        sqlite3_prepare_v2(db, "SELECT name FROM pragma_table_info('\(table)') ORDER BY cid", -1, &st, nil)
        defer { sqlite3_finalize(st) }
        var out: [String] = []
        while sqlite3_step(st) == SQLITE_ROW { out.append(String(cString: sqlite3_column_text(st, 0))) }
        return out
    }

    /// dismissals and deleted_hashes exist with the spec's columns.
    private func assertVersion2Tables() {
        var db: OpaquePointer?
        XCTAssertEqual(sqlite3_open(dbURL.path, &db), SQLITE_OK)
        XCTAssertEqual(columns(db, "dismissals"), ["key", "kind", "untilEpochDay", "createdAt"])
        XCTAssertEqual(columns(db, "deleted_hashes"), ["rawHash", "deletedAt"])
        XCTAssertEqual(columns(db, "accounts"), ["key", "last4", "bank", "type", "nickname", "mine", "linkedTo", "manual", "createdAt"])
        XCTAssertEqual(columns(db, "self_ids"), ["value", "kind", "createdAt"])
        sqlite3_close(db)
    }

    /// A database written by the first app version (user_version 0: no card_events, dismissals or
    /// deleted_hashes) migrates straight to 2 and keeps its rows.
    func testMigratesVersion0DatabaseInPlace() throws {
        let repo0 = try Repository(store: try SQLiteStore(url: dbURL))
        repo0.ingest(SmsParser.parse(sender: "AD-HDFCBK", body: "Sent Rs.250.00 From HDFC Bank A/C *1234 To SWIGGY On 24/12/26 Ref 436512345678", timestamp: t0).record!)
        repo0.setBudget(nil, 50_000_00)
        repo0.detachStore()
        // Turn it back into the old schema.
        var db: OpaquePointer?
        XCTAssertEqual(sqlite3_open(dbURL.path, &db), SQLITE_OK)
        sql(db, "DROP TABLE card_events")
        sql(db, "DROP TABLE dismissals")
        sql(db, "DROP TABLE deleted_hashes")
        sql(db, "DROP TABLE accounts")
        sql(db, "DROP TABLE self_ids")
        sql(db, "PRAGMA user_version = 0")
        sqlite3_close(db)

        let store = try SQLiteStore(url: dbURL)
        XCTAssertEqual(try store.userVersion(), SQLiteStore.schemaVersion)
        XCTAssertGreaterThanOrEqual(SQLiteStore.schemaVersion, 3)
        let repo = try Repository(store: store)
        XCTAssertEqual(repo.txns.count, 1)
        XCTAssertEqual(repo.records.count, 1)
        XCTAssertEqual(repo.budgets["ALL"], 50_000_00)
        XCTAssertTrue(repo.cardEvents.isEmpty)
        XCTAssertTrue(repo.addCardEvent(CardAlerts.parse(sender: "AD-HDFCBK", body: statementSms, timestamp: t0)!))
        repo.detachStore()

        // Unique index on rawHash exists; reopening keeps the event (and doesn't re-run the migration).
        XCTAssertEqual(sqlite3_open(dbURL.path, &db), SQLITE_OK)
        var st: OpaquePointer?
        sqlite3_prepare_v2(db, "SELECT \"unique\" FROM pragma_index_list('card_events') WHERE name = 'index_card_events_rawHash'", -1, &st, nil)
        XCTAssertEqual(sqlite3_step(st), SQLITE_ROW)
        XCTAssertEqual(sqlite3_column_int(st, 0), 1)
        sqlite3_finalize(st)
        sqlite3_close(db)
        let again = try Repository(store: try SQLiteStore(url: dbURL))
        XCTAssertEqual(again.allCardEvents.count, 1)
        let e = again.allCardEvents[0]
        XCTAssertEqual(e.type, .STATEMENT)
        XCTAssertEqual(e.amountPaise, 18_240_50)
        XCTAssertEqual(e.minDuePaise, 920_00)
        XCTAssertEqual(e.dueDate, EpochDay.of(year: 2027, month: 1, day: 5))
        XCTAssertEqual(again.txns.count, 1)
        again.detachStore()
        assertVersion2Tables()
    }

    /// A version-1 database (money assistant: card_events, no dismissals / deleted_hashes) gains the
    /// two tables; transactions, records, budgets and card events stay.
    func testMigratesVersion1DatabaseInPlace() throws {
        let repo1 = try Repository(store: try SQLiteStore(url: dbURL))
        repo1.ingest(SmsParser.parse(sender: "AD-HDFCBK", body: "Sent Rs.250.00 From HDFC Bank A/C *1234 To SWIGGY On 24/12/26 Ref 436512345678", timestamp: t0).record!)
        repo1.setBudget(.FOOD, 6_000_00)
        XCTAssertTrue(repo1.addCardEvent(CardAlerts.parse(sender: "AD-HDFCBK", body: statementSms, timestamp: t0)!))
        repo1.detachStore()
        var db: OpaquePointer?
        XCTAssertEqual(sqlite3_open(dbURL.path, &db), SQLITE_OK)
        sql(db, "DROP TABLE dismissals")
        sql(db, "DROP TABLE deleted_hashes")
        sql(db, "DROP TABLE accounts")
        sql(db, "DROP TABLE self_ids")
        sql(db, "PRAGMA user_version = 1")
        sqlite3_close(db)

        let store = try SQLiteStore(url: dbURL)
        XCTAssertEqual(try store.userVersion(), SQLiteStore.schemaVersion)
        let repo = try Repository(store: store)
        XCTAssertEqual(repo.txns.count, 1)
        XCTAssertEqual(repo.records.count, 1)
        XCTAssertEqual(repo.budgets["FOOD"], 6_000_00)
        XCTAssertEqual(repo.allCardEvents.count, 1)
        XCTAssertTrue(repo.dismissals.isEmpty)
        XCTAssertTrue(repo.deletedHashes.isEmpty)
        // The new tables work and keep their rows across a reopen.
        repo.dismiss("acct:1234", kind: .HIDE_ACCOUNT)
        repo.deleteTxns(repo.txns.keys)
        repo.detachStore()
        assertVersion2Tables()
        let again = try Repository(store: try SQLiteStore(url: dbURL))
        XCTAssertEqual(again.dismissals["acct:1234"]?.kind, .HIDE_ACCOUNT)
        XCTAssertEqual(again.deletedHashes.count, 3) // the SMS hash, its pasted-text alias and the deleted payment
        XCTAssertEqual(again.allCardEvents.count, 1)
    }

    func testLiveIngestStoresStatementThatSmsParserIgnores() throws {
        let repo = try Repository(store: try SQLiteStore(url: dbURL))
        XCTAssertEqual(SmsParser.parse(sender: "AD-HDFCBK", body: statementSms, timestamp: t0), .ignored)
        guard case .card(let e) = MessageIngest.logLive(.init(sender: "AD-HDFCBK", text: statementSms, timestamp: t0), into: repo) else {
            return XCTFail("statement not stored")
        }
        XCTAssertEqual(e.issuer, "HDFC")
        // Same SMS again through a second automation without a sender: one event.
        _ = MessageIngest.logLive(.init(sender: nil, text: statementSms, timestamp: t0 + 2000), into: repo)
        XCTAssertEqual(repo.cardEvents.count, 1)
        XCTAssertTrue(repo.openUnparsed.isEmpty)
        XCTAssertTrue(repo.txns.isEmpty)

        // A spend with a limit: a transaction and a limit snapshot.
        guard case .added(let r, .ADDED) = MessageIngest.logLive(.init(sender: "AD-ICICIT", text: limitSms, timestamp: t0), into: repo) else {
            return XCTFail("spend not added")
        }
        XCTAssertEqual(r.accountLast4, "4002")
        XCTAssertEqual(repo.allCardEvents.last?.type, .LIMIT)
        XCTAssertEqual(repo.allCardEvents.last?.amountPaise, 98_765_43)

        // Personal senders are refused.
        XCTAssertEqual(MessageIngest.logLive(.init(sender: "+919876543210", text: statementSms, timestamp: t0), into: repo), .ignored)
        XCTAssertEqual(repo.cardEvents.count, 2)
    }

    func testForeignSpendWithLimitStillGoesToSkipped() throws {
        let repo = try Repository(store: nil)
        let usd = "USD 11.80 spent on ICICI Bank Card XX4002 on 20-Oct-26 at OPENAI. Avl Lmt: INR 98,000.00"
        XCTAssertEqual(MessageIngest.logLive(.init(sender: "AD-ICICIT", text: usd, timestamp: t0), into: repo), .unparsed)
        XCTAssertEqual(repo.openUnparsed.count, 1)
        XCTAssertEqual(repo.allCardEvents.first?.type, .LIMIT)
        let res = MessageIngest.parsePasted(usd)
        XCTAssertEqual(res.unparsed.count, 1)
        XCTAssertEqual(res.cards.count, 1)
    }

    func testZeroStatementsAMonthApartAreBothKept() throws {
        let repo = try Repository(store: nil)
        let nil0 = "Dear Customer, statement for ICICI Bank Credit Card XX4002 has been generated. Total amount due is Rs 0.00. No payment is required."
        XCTAssertTrue(repo.addCardEvent(CardAlerts.parse(sender: "AD-ICICIT", body: nil0, timestamp: t0)!))
        XCTAssertTrue(repo.addCardEvent(CardAlerts.parse(sender: "AD-ICICIT", body: nil0, timestamp: t0 + 30 * 86_400_000)!))
    }

    func testPastedStatementWithFutureDueDate() {
        let zone = TimeZone(identifier: "Asia/Kolkata")!
        let now = EpochDay.ms(EpochDay.of(year: 2026, month: 12, day: 25), hour: 12, zone: zone)
        let e = MessageIngest.parsePasted(statementSms, now: now, zone: zone).cards.first
        XCTAssertEqual(e.map { EpochDay.from(ms: $0.timestamp, zone: zone) }, EpochDay.of(year: 2026, month: 12, day: 21))
    }

    func testNoSenderUsesIssuerFromText() {
        let e = MessageIngest.cardEvent(sender: nil, body: statementSms, timestamp: t0)
        XCTAssertEqual(e?.issuer, "HDFC")
        XCTAssertEqual(e?.cardLast4, "5678")
    }

    func testPastedStatementIsAddedOnceAndPlacedBeforeItsDueDate() throws {
        let zone = TimeZone(identifier: "Asia/Kolkata")!
        let now = EpochDay.ms(EpochDay.of(year: 2027, month: 2, day: 1), hour: 12, zone: zone)
        let paste = statementSms + "\n\nSent Rs.250.00 From HDFC Bank A/C *1234 To SWIGGY On 24/12/26 Ref 436512345678"
        let res = MessageIngest.parsePasted(paste, now: now, zone: zone)
        XCTAssertEqual(res.records.count, 1)
        XCTAssertEqual(res.cards.count, 1)
        XCTAssertEqual(res.ignored, 0)
        XCTAssertEqual(res.unparsed, [])
        let e = res.cards[0]
        // The only date in it is the due date (5 Jan), so it's placed 15 days earlier.
        XCTAssertEqual(EpochDay.from(ms: e.timestamp, zone: zone), EpochDay.of(year: 2026, month: 12, day: 21))
        let repo = try Repository(store: nil)
        XCTAssertEqual(repo.addCardEvents(res.cards), 1)
        XCTAssertEqual(repo.addCardEvents(MessageIngest.parsePasted(paste, now: now + 60_000, zone: zone).cards), 0)
    }

    func testBackupRoundTripAndWipe() throws {
        let repo = try Repository(store: try SQLiteStore(url: dbURL))
        repo.addCardEvent(CardAlerts.parse(sender: "AD-HDFCBK", body: statementSms, timestamp: t0)!)
        repo.addCardEvent(CardAlerts.parse(sender: "AD-ICICIT", body: limitSms, timestamp: t0)!)
        let file = try Backup.export(repo, passphrase: "correct horse")
        let json = try JSONSerialization.jsonObject(with: Backup.decrypt(file, passphrase: "correct horse")) as! [String: Any]
        XCTAssertEqual((json["cardEvents"] as? [[String: Any]])?.count, 2)
        let before = repo.allCardEvents

        try repo.wipe()
        XCTAssertTrue(repo.cardEvents.isEmpty)
        XCTAssertTrue(try Repository(store: try SQLiteStore(url: dbURL)).cardEvents.isEmpty)

        let target = try Repository(store: try SQLiteStore(url: dir.appendingPathComponent("other.sqlite")))
        try Backup.restore(file, passphrase: "correct horse", into: target)
        XCTAssertEqual(target.allCardEvents, before)
        // An old backup without the key restores with no card events.
        let old = try JSONSerialization.data(withJSONObject: ["version": 1, "txns": [], "records": []])
        XCTAssertTrue(try Backup.snapshot(fromJSON: old).cardEvents.isEmpty)
    }
}
