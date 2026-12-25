import XCTest
import SQLite3
@testable import PaisaLens

/// Reconciliation (docs/specs/reconciliation.md): the report's sections, the actions, the mark,
/// storage (user_version 4), backup.
@MainActor
final class ReconcileTests: XCTestCase {
    let zone = TimeZone(identifier: "Asia/Kolkata")!
    let day: Int64 = 86_400_000
    var dir: URL!

    override func setUp() async throws {
        dir = FileManager.default.temporaryDirectory.appendingPathComponent("pl-recon-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    }

    override func tearDown() async throws { try? FileManager.default.removeItem(at: dir) }

    var dbURL: URL { dir.appendingPathComponent("db.sqlite") }
    func memRepo() throws -> Repository { try Repository(store: nil, zone: zone) }

    /// `d` December 2026, at `hour` IST.
    func dec(_ d: Int, _ hour: Int = 10) -> Int64 { EpochDay.ms(EpochDay.of(year: 2026, month: 12, day: d), hour: hour, zone: zone) }
    func nov(_ d: Int, _ hour: Int = 10) -> Int64 { EpochDay.ms(EpochDay.of(year: 2026, month: 11, day: d), hour: hour, zone: zone) }
    var december: ReconPeriod { .month(YearMonth(2026, 12), zone: zone) }

    func rec(_ amount: Int64, _ d: Direction, _ ts: Int64, acct: String? = "1234", who: String = "SHOP", kind: Kind = .PAYMENT,
             channel: Channel = .UPI, source: Source = .SMS, balance: Int64? = nil, ref: String? = nil) -> ParsedRecord {
        let text = "\(d == .DEBIT ? "Debited" : "Credited") Rs.\(amount / 100) A/c XX\(acct ?? "----") \(who) at \(ts) \(ref ?? "")"
        return ParsedRecord(source: source, sender: source == .STATEMENT ? "stmt.csv" : "AD-HDFCBK", timestamp: ts, amountPaise: amount, direction: d,
                            kind: kind, channel: channel, ref: ref, accountLast4: acct, counterparty: who, balancePaise: balance,
                            rawHash: rawHashOf(source, "AD-HDFCBK", ts, text), raw: text, timeKnown: source != .STATEMENT)
    }

    func report(_ repo: Repository, _ key: String = "acct:1234", period: ReconPeriod? = nil, statement: StatementImport? = nil) -> Reconcile.Report {
        let scope = ReconScope(key: key, book: repo.book)
        let txns = Array(repo.txns.values)
        let recs: (Int64) -> [ParsedRecord] = { repo.records(of: $0).map(\.p) }
        let obs = Reconcile.observations(txns: txns, records: recs, scope: scope)
        return Reconcile.report(scope: scope, period: period ?? statement?.period ?? december, txns: txns, records: recs, balances: obs,
                                reviews: Array(repo.reviews.values), statement: statement, kept: repo.reconKept, zone: zone)
    }

    func spent(_ repo: Repository) -> Int64 { Insights(zone: zone).summary(repo.views, YearMonth(2026, 12)).netSpentPaise }

    // MARK: 1. balance check from a statement

    /// The statement's printed opening and closing vs the rows read: exact, then a skipped row
    /// shows as the difference with its raw text; adding it manually closes the check.
    func testStatementBalanceCheckExactAndWithSkippedRow() throws {
        let text = """
        Statement of Account A/c XXXX1234
        Date Narration Withdrawal Deposit Balance
        Opening Balance 10,000.00
        01/12/2026 UPI-SWIGGY-swiggy@icici-436512345678 450.00 9,550.00
        02/12/2026 NEFT CR-ACME PVT LTD-SALARY 5,000.00 14,550.00
        03/12/2026 ATM CASH WDL 2,000 S1AW000123
        04/12/2026 UPI-ZEPTO-zepto@ybl-436512345999 550.00 Dr 12,000.00
        Closing Balance 12,000.00
        """
        let rep = PdfStatementParser.parse(fileName: "dec.pdf", text: text, accountLast4: "1234", zone: zone)
        XCTAssertEqual(rep.records.count, 3)
        XCTAssertEqual(rep.skippedRows, 1)
        XCTAssertEqual(rep.skippedLines, ["03/12/2026 ATM CASH WDL 2,000 S1AW000123"])
        XCTAssertEqual(rep.openingPaise, 10_000_00)
        XCTAssertEqual(rep.closingPaise, 12_000_00)

        let repo = try memRepo()
        repo.ingestAll(rep.records)
        let id = repo.addStatementImport(StatementImport(id: 0, accountKey: "acct:1234", fileName: "dec.pdf", fromDay: EpochDay.from(ms: dec(1), zone: zone),
                                                         toDay: EpochDay.from(ms: dec(4), zone: zone), openingPaise: rep.openingPaise, closingPaise: rep.closingPaise,
                                                         rows: 3, skipped: 1, skippedLines: rep.skippedLines, importedAt: dec(5)))
        let s = try XCTUnwrap(repo.statementImports[id])
        var r = report(repo, statement: s)
        let c = try XCTUnwrap(r.statementCheck)
        XCTAssertEqual(c.creditsPaise, 5_000_00)
        XCTAssertEqual(c.debitsPaise, 1_000_00)
        XCTAssertEqual(c.differencePaise, -2_000_00, "the skipped ATM withdrawal")
        XCTAssertEqual(r.skippedLines.count, 1)
        XCTAssertFalse(r.isClean)
        XCTAssertEqual(r.statementOnly.count, 3, "no bank messages for these rows: all added by the import")
        XCTAssertEqual(r.notOnStatement, [])

        // Add manually (the prefilled guess) → the check closes.
        let g = SkippedRowGuess.guess(s.skippedLines[0])
        XCTAssertEqual(g.day, EpochDay.from(ms: dec(3), zone: zone))
        XCTAssertEqual(g.direction, .DEBIT)
        XCTAssertNil(g.amountPaise, "2,000 has no paise, so the user types it")
        XCTAssertEqual(repo.addStatementRow(s.skippedLines[0], statement: s, amountPaise: 2_000_00, direction: .DEBIT, day: g.day!), .ADDED)
        r = report(repo, statement: s)
        XCTAssertEqual(r.statementCheck?.differencePaise, 0)
        XCTAssertTrue(r.isClean)

        // Importing the same file again keeps one row of meta.
        XCTAssertEqual(repo.addStatementImport(s), id)
        XCTAssertEqual(repo.statementImports.count, 1)
    }

    /// No printed balances: opening and closing come from the running balances, oldest-first or newest-first.
    func testBalanceEndsFromRunningBalance() throws {
        let oldestFirst = "Date,Narration,Withdrawal Amt.,Deposit Amt.,Closing Balance\n01/12/2026,UPI-A,100.00,,900.00\n02/12/2026,NEFT CR,,500.00,1400.00\n03/12/2026,UPI-B,400.00,,1000.00\n"
        let a = StatementImporter.import(fileName: "a.csv", content: oldestFirst, accountLast4: "1234", zone: zone)
        XCTAssertEqual(a.openingPaise, 1_000_00)
        XCTAssertEqual(a.closingPaise, 1_000_00)
        let newestFirst = "Date,Narration,Withdrawal Amt.,Deposit Amt.,Closing Balance\n03/12/2026,UPI-B,400.00,,1000.00\n02/12/2026,NEFT CR,,500.00,1400.00\n01/12/2026,UPI-A,100.00,,900.00\n01/12/2026,garbled,abc,,\n"
        let b = StatementImporter.import(fileName: "b.csv", content: newestFirst, accountLast4: "1234", zone: zone)
        XCTAssertEqual(b.openingPaise, 1_000_00)
        XCTAssertEqual(b.closingPaise, 1_000_00)
        XCTAssertEqual(b.skippedLines, ["01/12/2026,garbled,abc,,"])
    }

    // MARK: 1. balance chain from bank messages

    /// A missing ₹2,000 debit: the chain points at the two balances around it, and the
    /// adjustment closes it without counting as spending.
    func testSmsBalanceChainGapLocatedAndAdjustmentClosesIt() throws {
        let repo = try memRepo()
        repo.ingestAll([
            rec(10_000_00, .CREDIT, dec(1), who: "ACME", balance: 50_000_00, ref: "100000000001"),
            rec(1_000_00, .DEBIT, dec(2), who: "SWIGGY", balance: 49_000_00, ref: "100000000002"),
            rec(500_00, .DEBIT, dec(3), who: "ZEPTO", balance: 48_500_00, ref: "100000000003"),
            rec(300_00, .DEBIT, dec(5), who: "UBER", balance: 46_200_00, ref: "100000000005"),
            rec(200_00, .DEBIT, dec(6), who: "CAFE", balance: 46_000_00, ref: "100000000006"),
        ])
        var r = report(repo)
        let c = try XCTUnwrap(r.chainCheck)
        XCTAssertEqual(c.observations, 5)
        XCTAssertEqual(c.differencePaise, -2_000_00)
        let g = try XCTUnwrap(c.gap)
        XCTAssertEqual(g.from.balancePaise, 48_500_00)
        XCTAssertEqual(g.to.balancePaise, 46_200_00)
        XCTAssertEqual(g.differencePaise, -2_000_00)
        let names = g.txnIds.compactMap { repo.txns[$0]?.counterparty }
        XCTAssertEqual(names, ["ZEPTO", "UBER", "CAFE"], "the transactions around the gap")
        XCTAssertNil(r.notOnStatement, "no statement: section 3 is hidden")
        XCTAssertFalse(r.isClean)

        let spentBefore = spent(repo)
        let adj = repo.addAdjustment(accountLast4: "1234", amountPaise: 2_000_00, direction: .DEBIT, timestamp: g.to.timestamp - 1)
        r = report(repo)
        XCTAssertEqual(r.chainCheck?.differencePaise, 0)
        XCTAssertNil(r.chainCheck?.gap)
        XCTAssertTrue(r.isClean)
        let t = try XCTUnwrap(repo.txns[adj])
        XCTAssertEqual(t.category, .OTHER)
        XCTAssertTrue(t.excluded && t.categoryLocked)
        XCTAssertEqual(t.note, Reconcile.ADJUSTMENT_NOTE)
        XCTAssertEqual(spent(repo), spentBefore, "an adjustment isn't spending")
        XCTAssertEqual(repo.txns.count, 6, "never merged with another payment")
    }

    /// Out-of-order messages that cancel out leave no gap.
    func testChainToleratesCompensatingSteps() throws {
        let repo = try memRepo()
        repo.ingestAll([
            rec(100_00, .DEBIT, dec(1), balance: 1_000_00, ref: "200000000001"),
            rec(200_00, .DEBIT, dec(2), balance: 700_00, ref: "200000000002"),   // arrived before the 100 below
            rec(100_00, .DEBIT, dec(2, 11), balance: 700_00, ref: "200000000003"),
        ])
        let c = try XCTUnwrap(report(repo).chainCheck)
        XCTAssertEqual(c.differencePaise, 0)
        XCTAssertNil(c.gap)
    }

    /// A debit card linked to the account: its payments move the account's balance.
    func testLinkedCardCounted() throws {
        let repo = try memRepo()
        repo.ingestAll([
            rec(100_00, .DEBIT, dec(1), balance: 10_000_00, ref: "300000000001"),
            rec(1_500_00, .DEBIT, dec(2), acct: "5678", who: "AMAZON", channel: .CARD, ref: "300000000002"),
            rec(500_00, .DEBIT, dec(3), balance: 8_000_00, ref: "300000000003"),
        ])
        XCTAssertEqual(report(repo).chainCheck?.differencePaise, -1_500_00, "not linked: the card spend is unaccounted")
        repo.saveAccount(AccountRow(key: "acct:5678", last4: "5678", type: .DEBIT_CARD, linkedTo: "acct:1234", createdAt: dec(1)))
        let r = report(repo)
        XCTAssertEqual(r.chainCheck?.differencePaise, 0)
        XCTAssertTrue(r.scope.contains("5678"))
    }

    // MARK: 3. in the app, not on the statement

    func testNotOnStatementListsDuplicateAndWrongAccountWithActions() throws {
        let repo = try memRepo()
        let rows = [rec(450_00, .DEBIT, dec(1, 12), who: "SWIGGY", source: .STATEMENT, balance: 9_550_00),
                    rec(5_000_00, .CREDIT, dec(2, 12), who: "ACME", source: .STATEMENT, balance: 14_550_00)]
        repo.ingestAll([
            rec(450_00, .DEBIT, dec(1, 9), who: "SWIGGY", ref: "400000000001"),
            // The same Swiggy order logged again the next morning from a second message with another reference: a duplicate.
            rec(450_00, .DEBIT, dec(2, 8), who: "SWIGGY", ref: "400000000009"),
            // A payment that was on the other account.
            rec(700_00, .DEBIT, dec(2, 9), who: "DMART", ref: "400000000002"),
            rec(999_00, .DEBIT, dec(3, 9), who: "IRCTC", ref: "400000000003"),
            rec(120_00, .DEBIT, dec(3, 18), who: "CHAI", ref: "400000000004"),
        ])
        repo.ingestAll(rows)
        let s = StatementImport(id: 1, accountKey: "acct:1234", fileName: "stmt.csv", fromDay: EpochDay.from(ms: dec(1), zone: zone),
                                toDay: EpochDay.from(ms: dec(3), zone: zone), openingPaise: 10_000_00, closingPaise: 14_550_00,
                                rows: 2, skipped: 0, importedAt: dec(4))
        repo.addStatementImport(s)
        var r = report(repo, statement: s)
        XCTAssertEqual(r.statementCheck?.differencePaise, 0)
        func who(_ ids: [Int64]?) -> [String] { (ids ?? []).compactMap { repo.txns[$0]?.counterparty }.sorted() }
        XCTAssertEqual(who(r.notOnStatement), ["CHAI", "DMART", "IRCTC", "SWIGGY"], "the duplicate and the wrong-account payment are listed")
        XCTAssertFalse(r.isClean)

        let dup = r.notOnStatement!.first { repo.txns[$0]?.counterparty == "SWIGGY" }!
        let wrong = r.notOnStatement!.first { repo.txns[$0]?.counterparty == "DMART" }!
        let failed = r.notOnStatement!.first { repo.txns[$0]?.counterparty == "IRCTC" }!
        let keep = r.notOnStatement!.first { repo.txns[$0]?.counterparty == "CHAI" }!

        // Delete (with undo).
        let undo = try XCTUnwrap(repo.deleteTxns([dup]))
        XCTAssertEqual(who(report(repo, statement: s).notOnStatement), ["CHAI", "DMART", "IRCTC"])
        XCTAssertTrue(repo.undoDelete(undo))
        XCTAssertEqual(who(report(repo, statement: s).notOnStatement), ["CHAI", "DMART", "IRCTC", "SWIGGY"])
        repo.deleteTxns([dup])

        // Move to account…: gone from this report; the records move too, so a later merge keeps it there.
        let moved = try XCTUnwrap(repo.moveTxn(wrong, toLast4: "9876"))
        XCTAssertEqual(repo.txns[wrong]?.accountLast4, "9876")
        XCTAssertTrue(repo.records(of: wrong).allSatisfy { $0.p.accountLast4 == "9876" })
        repo.ingest(rec(700_00, .DEBIT, dec(2, 9) + 60_000, acct: nil, who: "DMART", channel: .UPI, source: .NOTIFICATION, ref: "400000000002"))
        XCTAssertEqual(repo.records(of: wrong).count, 2, "merged by reference")
        XCTAssertEqual(repo.txns[wrong]?.accountLast4, "9876")
        XCTAssertTrue(repo.restore(moved))
        XCTAssertEqual(repo.txns[wrong]?.accountLast4, "1234", "undo")
        repo.moveTxn(wrong, toLast4: "9876")

        // Mark as failed/reversed: excluded, kind FAILED on the records, survives a later merge.
        repo.markFailed(failed)
        XCTAssertEqual(repo.txns[failed]?.kind, .FAILED)
        XCTAssertEqual(repo.txns[failed]?.excluded, true)
        repo.ingest(rec(999_00, .DEBIT, dec(3, 9) + 60_000, acct: nil, who: "IRCTC", source: .NOTIFICATION, ref: "400000000003"))
        XCTAssertEqual(repo.records(of: failed).count, 2)
        XCTAssertEqual(repo.txns[failed]?.kind, .FAILED)

        // Keep.
        repo.setKept(keep, true)
        r = report(repo, statement: s)
        XCTAssertEqual(r.notOnStatement, [])
        XCTAssertEqual(r.keptCount, 1)
        XCTAssertTrue(r.isClean)
        XCTAssertTrue(repo.indexesConsistent())
    }

    // MARK: 4. mismatches, 5. duplicates (pure)

    func testMismatchAndDuplicateDetection() {
        let scope = ReconScope(key: "acct:1234", members: [])
        func t(_ id: Int64, _ a: Int64, _ ts: Int64) -> TxnEntity {
            TxnEntity(id: id, amountPaise: a, direction: .DEBIT, kind: .PAYMENT, channel: .UPI, timestamp: ts, category: .OTHER, accountLast4: "1234", timeKnown: true)
        }
        let txns = [t(1, 1_000_00, dec(1)), t(2, 500_00, dec(2)), t(3, 300_00, dec(5)), t(4, 300_00, dec(5, 11)), t(5, 80_00, dec(6))]
        let recs: [Int64: [ParsedRecord]] = [
            1: [rec(1_000_00, .DEBIT, dec(1), source: .STATEMENT), rec(1_050_00, .DEBIT, dec(1))],   // amount differs
            2: [rec(500_00, .DEBIT, dec(5), source: .STATEMENT), rec(500_00, .DEBIT, dec(2))],       // 3 days apart
            3: [rec(300_00, .DEBIT, dec(5))], 4: [rec(300_00, .DEBIT, dec(5, 11), ref: "x")],
            5: [rec(80_00, .DEBIT, dec(6, 12), source: .STATEMENT), rec(80_00, .DEBIT, dec(7))],    // next day: fine
        ]
        let reviews = [ReviewEntity(id: 7, txnId: 4, otherTxnId: 3, asTransfer: false, score: 60),
                       ReviewEntity(id: 8, txnId: 99, otherTxnId: 98, asTransfer: false, score: 60),
                       ReviewEntity(id: 9, txnId: 4, otherTxnId: 3, asTransfer: false, score: 60, resolved: true)]
        let r = Reconcile.report(scope: scope, period: december, txns: txns, records: { recs[$0] ?? [] }, balances: [],
                                 reviews: reviews, statement: nil, zone: zone)
        XCTAssertEqual(r.mismatches.map(\.txnId), [1, 2])
        XCTAssertTrue(r.mismatches[0].amountDiffers)
        XCTAssertEqual(r.mismatches[1].dayDrift, 3)
        XCTAssertEqual(r.duplicateReviews, [7], "open questions on this account only")
        XCTAssertFalse(r.hasBalanceCheck)
        XCTAssertFalse(r.isClean)
        let kept = Reconcile.report(scope: scope, period: december, txns: txns, records: { recs[$0] ?? [] }, balances: [],
                                    reviews: [], statement: nil, kept: [recs[1]![0].rawHash, recs[2]![1].rawHash], zone: zone)
        XCTAssertEqual(kept.mismatches, [])
        XCTAssertTrue(kept.isClean)
    }

    // MARK: 6. the mark

    func testReconciledMarkClearedByLaterEdit() throws {
        let repo = try memRepo()
        repo.ingestAll([
            rec(400_00, .DEBIT, nov(10), who: "SWIGGY", ref: "500000000001"),
            rec(900_00, .DEBIT, nov(20), who: "ZEPTO", ref: "500000000002"),
        ])
        repo.saveAccount(AccountRow(key: "acct:5678", last4: "5678", type: .DEBIT_CARD, linkedTo: "acct:1234", createdAt: nov(1)))
        let through = EpochDay.from(ms: nov(30), zone: zone)
        repo.markReconciled(accountKey: "acct:1234", throughDay: through, closingPaise: 10_000_00)
        XCTAssertEqual(repo.reconciled("acct:1234")?.throughDay, through)
        let swiggy = repo.allTxns.first { $0.counterparty == "SWIGGY" }!.id

        // Category, note, exclusion and a later transaction don't move money on or before the day.
        repo.setCategory(swiggy, .FOOD, applyToMerchant: true)
        repo.setNote(swiggy, "lunch")
        repo.ingest(rec(100_00, .DEBIT, dec(2), who: "LATER", ref: "500000000003"))
        repo.ingest(rec(100_00, .DEBIT, nov(15), acct: "9876", who: "OTHER ACCOUNT", ref: "500000000004"))
        XCTAssertNotNil(repo.reconciled("acct:1234"))
        XCTAssertNil(repo.reconCleared["acct:1234"])

        // A payment on the linked card on 15 Nov does.
        repo.ingest(rec(250_00, .DEBIT, nov(15), acct: "5678", who: "AMAZON", channel: .CARD, ref: "500000000005"))
        XCTAssertNil(repo.reconciled("acct:1234"))
        XCTAssertEqual(repo.reconCleared["acct:1234"], through, "the small note")

        // Marked again; a delete on or before the day clears it too.
        repo.markReconciled(accountKey: "acct:1234", throughDay: through, closingPaise: nil)
        XCTAssertNil(repo.reconCleared["acct:1234"])
        repo.deleteTxns([swiggy])
        XCTAssertNil(repo.reconciled("acct:1234"))
    }

    // MARK: storage, backup

    func sampleImport(_ id: Int64 = 0) -> StatementImport {
        StatementImport(id: id, accountKey: "acct:1234", fileName: "nov.pdf", fromDay: EpochDay.from(ms: nov(1), zone: zone),
                        toDay: EpochDay.from(ms: nov(30), zone: zone), openingPaise: 1_000_00, closingPaise: 2_000_00, rows: 12, skipped: 1,
                        skippedLines: ["03/11/2026 ATM \"CASH\" 2,000"], importedAt: dec(1))
    }

    func testBackupRoundTripAndWipe() throws {
        let repo = try Repository(store: try SQLiteStore(url: dbURL), zone: zone)
        repo.ingest(rec(400_00, .DEBIT, nov(10), ref: "600000000001"))
        let id = repo.addStatementImport(sampleImport())
        repo.markReconciled(accountKey: "acct:1234", throughDay: EpochDay.from(ms: nov(30), zone: zone), closingPaise: 2_000_00, now: dec(1))
        let data = try Backup.json(repo.snapshot)
        let root = try XCTUnwrap(try JSONSerialization.jsonObject(with: data) as? [String: Any])
        let rc = try XCTUnwrap((root["reconciliations"] as? [[String: Any]])?.first)
        XCTAssertEqual(Set(rc.keys), ["a", "d", "c", "t"])
        let si = try XCTUnwrap((root["statementImports"] as? [[String: Any]])?.first)
        XCTAssertEqual(Set(si.keys), ["id", "a", "f", "fd", "td", "o", "c", "r", "s", "st", "t"])

        let other = try memRepo()
        try other.replaceAll(with: try Backup.snapshot(fromJSON: data))
        XCTAssertEqual(other.statementImports[id], repo.statementImports[id])
        XCTAssertEqual(other.reconciled("acct:1234"), repo.reconciled("acct:1234"), "restoring the transactions doesn't clear the mark")
        XCTAssertEqual(other.statementImports[id]?.skippedLines, ["03/11/2026 ATM \"CASH\" 2,000"])

        // "st" given as an array (another writer) and absent keys (older backups) both read.
        var alt = root
        var s2 = si; s2["st"] = ["a row"]; alt["statementImports"] = [s2]
        XCTAssertEqual(try Backup.snapshot(fromJSON: try JSONSerialization.data(withJSONObject: alt)).statementImports.first?.skippedLines, ["a row"])
        alt["statementImports"] = nil; alt["reconciliations"] = nil
        let old = try Backup.snapshot(fromJSON: try JSONSerialization.data(withJSONObject: alt))
        XCTAssertTrue(old.statementImports.isEmpty && old.reconciliations.isEmpty)

        // Persisted, then wiped.
        repo.setKept(repo.allTxns[0].id, true)
        repo.detachStore()
        let again = try Repository(store: try SQLiteStore(url: dbURL), zone: zone)
        XCTAssertEqual(again.statementImports.count, 1)
        XCTAssertNotNil(again.reconciled("acct:1234"))
        XCTAssertEqual(again.reconKept.count, 1)
        try again.wipe()
        XCTAssertTrue(again.statementImports.isEmpty && again.reconciliations.isEmpty && again.reconKept.isEmpty)
        again.detachStore()
        let wiped = try Repository(store: try SQLiteStore(url: dbURL), zone: zone)
        XCTAssertTrue(wiped.statementImports.isEmpty && wiped.reconciliations.isEmpty && wiped.reconKept.isEmpty, "wipe clears both tables")
    }

    private func sql(_ db: OpaquePointer?, _ s: String) { XCTAssertEqual(sqlite3_exec(db, s, nil, nil, nil), SQLITE_OK, s) }

    private func columns(_ table: String) -> [String] {
        var db: OpaquePointer?
        XCTAssertEqual(sqlite3_open(dbURL.path, &db), SQLITE_OK)
        defer { sqlite3_close(db) }
        var st: OpaquePointer?
        sqlite3_prepare_v2(db, "SELECT name FROM pragma_table_info('\(table)') ORDER BY cid", -1, &st, nil)
        defer { sqlite3_finalize(st) }
        var out: [String] = []
        while sqlite3_step(st) == SQLITE_ROW { out.append(String(cString: sqlite3_column_text(st, 0))) }
        return out
    }

    private func assertVersion4Tables() {
        XCTAssertEqual(columns("reconciliations"), ["accountKey", "throughDay", "closingPaise", "createdAt"])
        XCTAssertEqual(columns("statement_imports"), ["id", "accountKey", "fileName", "fromDay", "toDay", "openingPaise", "closingPaise",
                                                      "rows", "skipped", "skippedText", "importedAt"])
    }

    /// Rewinds the file to an older schema: drops the tables added after `version`.
    private func rewind(to version: Int32) throws {
        var db: OpaquePointer?
        XCTAssertEqual(sqlite3_open(dbURL.path, &db), SQLITE_OK)
        var drop = ["reconciliations", "statement_imports"]
        if version < 3 { drop += ["accounts", "self_ids"] }
        if version < 2 { drop += ["dismissals", "deleted_hashes"] }
        if version < 1 { drop += ["card_events"] }
        for t in drop { sql(db, "DROP TABLE \(t)") }
        sql(db, "PRAGMA user_version = \(version)")
        sqlite3_close(db)
    }

    func testMigratesVersion3And0DatabasesTo4() throws {
        for from: Int32 in [3, 0] {
            try? FileManager.default.removeItem(at: dir)
            try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
            let r = try Repository(store: try SQLiteStore(url: dbURL), zone: zone)
            r.ingest(rec(400_00, .DEBIT, nov(10), ref: "700000000001"))
            r.setBudget(nil, 50_000_00)
            if from >= 3 { r.saveAccount(AccountRow(key: "acct:1234", last4: "1234", nickname: "Salary", createdAt: nov(1))) }
            r.detachStore()
            try rewind(to: from)

            let store = try SQLiteStore(url: dbURL)
            XCTAssertEqual(try store.userVersion(), SQLiteStore.schemaVersion)
            XCTAssertGreaterThanOrEqual(SQLiteStore.schemaVersion, 4)
            let repo = try Repository(store: store, zone: zone)
            XCTAssertEqual(repo.txns.count, 1, "from \(from)")
            XCTAssertEqual(repo.budgets["ALL"], 50_000_00)
            if from >= 3 { XCTAssertEqual(repo.accountRows["acct:1234"]?.nickname, "Salary") }
            XCTAssertTrue(repo.statementImports.isEmpty && repo.reconciliations.isEmpty)
            repo.addStatementImport(sampleImport())
            repo.markReconciled(accountKey: "acct:1234", throughDay: EpochDay.from(ms: nov(30), zone: zone), closingPaise: nil)
            repo.detachStore()
            assertVersion4Tables()
            let again = try Repository(store: try SQLiteStore(url: dbURL), zone: zone)
            XCTAssertEqual(again.statementImports.first?.value, sampleImport(1))
            XCTAssertNotNil(again.reconciled("acct:1234"))
            XCTAssertEqual(again.txns.count, 1)
            again.detachStore()
        }
    }
}
