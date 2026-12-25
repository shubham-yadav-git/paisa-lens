import XCTest
@testable import PaisaLens

/// Store behaviour: SQLite persistence, spool + drain, duplicate handling for Shortcuts and paste,
/// encrypted backup, wipe.
@MainActor
final class RepositoryTests: XCTestCase {
    var dir: URL!

    override func setUp() async throws {
        dir = FileManager.default.temporaryDirectory.appendingPathComponent("pl-test-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    }

    override func tearDown() async throws {
        try? FileManager.default.removeItem(at: dir)
    }

    func makeRepo() throws -> Repository {
        let d = try Storage.dataDirectory(base: dir)
        return try Repository(store: try SQLiteStore(url: d.appendingPathComponent("db.sqlite")))
    }

    let swiggy = "Sent Rs.250.00 From HDFC Bank A/C *1234 To SWIGGY On 24/12/26 Ref 436512345678"
    let chai = "Sent Rs.20.00 From HDFC Bank A/C *1234 To CHAI POINT On 24/12/26"

    func testPersistsAcrossReopen() throws {
        var repo: Repository? = try makeRepo()
        let r = SmsParser.parse(sender: "AD-HDFCBK", body: swiggy, timestamp: 1_766_570_400_000).record!
        XCTAssertEqual(repo!.ingest(r), .ADDED)
        repo!.setBudget(.FOOD, 500_000)
        let id = repo!.allTxns[0].id
        repo!.setCategory(id, .SHOPPING, applyToMerchant: true)
        repo = nil
        let again = try makeRepo()
        XCTAssertEqual(again.txns.count, 1)
        XCTAssertEqual(again.allTxns[0].category, .SHOPPING)
        XCTAssertEqual(again.budgets["FOOD"], 500_000)
        XCTAssertEqual(again.overrides[Similarity.key("SWIGGY")], .SHOPPING)
        XCTAssertEqual(again.ingest(r), .DUPLICATE)
    }

    func testDataDirectoryIsExcludedFromBackup() throws {
        let d = try Storage.dataDirectory(base: dir)
        XCTAssertEqual(try d.resourceValues(forKeys: [.isExcludedFromBackupKey]).isExcludedFromBackup, true)
        let s = try Storage.spoolDirectory(base: dir)
        XCTAssertEqual(try s.resourceValues(forKeys: [.isExcludedFromBackupKey]).isExcludedFromBackup, true)
    }

    func testSpoolThenDrain() throws {
        let repo = try makeRepo()
        let spool = Spool(dir: try Storage.spoolDirectory(base: dir))
        try spool.add(.init(sender: "AD-HDFCBK", text: swiggy, timestamp: 1_766_570_400_000))
        try spool.add(.init(sender: nil, text: chai, timestamp: 1_766_570_460_000))
        XCTAssertEqual(spool.pendingCount, 2)
        var results: [MessageIngest.Result] = []
        XCTAssertEqual(spool.drain { results.append(MessageIngest.logLive($0, into: repo)) }, 2)
        XCTAssertEqual(spool.pendingCount, 0)
        XCTAssertEqual(repo.txns.count, 2)
        XCTAssertEqual(Set(repo.allTxns.map(\.amountPaise)), [25000, 2000])
    }

    func testTwoAutomationsForOneSmsGiveOneTransaction() throws {
        let repo = try makeRepo()
        // Same SMS, two automations ("debited" and "Rs") fire a second apart, no reference number.
        let a = MessageIngest.logLive(.init(sender: "AD-HDFCBK", text: chai, timestamp: 1_766_570_400_000), into: repo)
        let b = MessageIngest.logLive(.init(sender: "AD-HDFCBK", text: chai, timestamp: 1_766_570_401_000), into: repo)
        guard case .added(_, .ADDED) = a, case .added(_, .DUPLICATE) = b else { return XCTFail("\(a) \(b)") }
        // Without a sender too.
        let c = MessageIngest.logLive(.init(sender: nil, text: chai, timestamp: 1_766_570_402_000), into: repo)
        let d = MessageIngest.logLive(.init(sender: nil, text: chai, timestamp: 1_766_570_403_000), into: repo)
        guard case .added(_, .DUPLICATE) = c, case .added(_, .DUPLICATE) = d else { return XCTFail("\(c) \(d)") }
        // Two genuinely separate chai payments an hour apart stay two.
        _ = MessageIngest.logLive(.init(sender: "AD-HDFCBK", text: chai, timestamp: 1_766_570_400_000 + 3_600_000), into: repo)
        XCTAssertEqual(repo.allTxns.filter { $0.amountPaise == 2000 }.count, 2)
    }

    func testRepasteAndPasteAfterShortcutAddNothing() throws {
        let repo = try makeRepo()
        let zone = TimeZone(identifier: "Asia/Kolkata")!
        let now = StatementImporter.Day(year: 2026, month: 12, day: 25).timestamp(hour: 12, zone: zone)
        // The Shortcut logged the chai SMS live on 24 Dec at 15:30.
        let live = StatementImporter.Day(year: 2026, month: 12, day: 24).timestamp(hour: 15, zone: zone)
        _ = MessageIngest.logLive(.init(sender: "AD-HDFCBK", text: chai, timestamp: live), into: repo)
        XCTAssertEqual(repo.txns.count, 1)
        // Later the user pastes the same chai SMS plus Swiggy.
        let paste = chai + "\n\n" + swiggy
        let first = repo.ingestAll(MessageIngest.parsePasted(paste, now: now, zone: zone).records)
        XCTAssertEqual(first[.ADDED], 1)
        XCTAssertEqual(first[.DUPLICATE], 1)
        // Pasting both again adds nothing.
        let second = repo.ingestAll(MessageIngest.parsePasted(paste, now: now, zone: zone).records)
        XCTAssertEqual(second[.DUPLICATE], 2)
        XCTAssertEqual(repo.txns.count, 2)
        // The pasted Swiggy row has a date but no time.
        let s = repo.allTxns.first { $0.amountPaise == 25000 }!
        XCTAssertFalse(s.timeKnown)
        XCTAssertEqual(YearMonth.of(s.timestamp, zone), YearMonth(2026, 12))
    }

    func testStatementMergesWithSmsByRef() throws {
        let repo = try makeRepo()
        let zone = TimeZone(identifier: "Asia/Kolkata")!
        let sms = SmsParser.parse(sender: "AD-HDFCBK", body: "Sent Rs.450.00 From HDFC Bank A/C *1234 To SWIGGY On 24/12/26 Ref 436512345678",
                                  timestamp: StatementImporter.Day(year: 2026, month: 12, day: 24).timestamp(hour: 20, zone: zone)).record!
        repo.ingest(sms)
        let rep = StatementImporter.import(fileName: "hdfc.csv", content: OtherParsersTests.hdfcCsv, accountLast4: "1234", zone: zone)
        let c = repo.ingestAll(rep.records)
        XCTAssertEqual(c[.MERGED], 1)
        XCTAssertEqual(c[.ADDED], 1)
        let t = repo.allTxns.first { $0.amountPaise == 45000 }!
        XCTAssertEqual(repo.records(of: t.id).count, 2)
        XCTAssertTrue(t.timeKnown) // the SMS time wins over the statement's noon
        // Separate them again.
        repo.unmerge(repo.records(of: t.id).last!.id)
        XCTAssertEqual(repo.txns.count, 3)
    }

    func testReversalOffsetsAndTransferLinks() throws {
        let repo = try makeRepo()
        let t0: Int64 = 1_766_570_400_000
        repo.ingest(SmsParser.parse(sender: "AD-HDFCBK", body: "Sent Rs.300.00 From HDFC Bank A/C *1234 To ZOMATO On 24/12/26 Ref 436512345690", timestamp: t0).record!)
        XCTAssertEqual(repo.ingest(SmsParser.parse(sender: "AD-HDFCBK", body: "Rs.300.00 credited to your A/c XX1234 towards reversal of UPI txn Ref 436512345690", timestamp: t0 + 1_800_000).record!), .LINKED)
        let rev = repo.allTxns.first { $0.direction == .CREDIT }!
        XCTAssertEqual(rev.category, .REFUND)
        XCTAssertEqual(rev.counterparty, "ZOMATO")
        XCTAssertNotNil(rev.offsetOfId)
    }

    func testReviewAcceptMerges() throws {
        let repo = try makeRepo()
        let zone = TimeZone(identifier: "Asia/Kolkata")!
        let day = StatementImporter.Day(year: 2026, month: 12, day: 24)
        repo.ingest(SmsParser.parse(sender: "BZ-HDFCBK", body: "Spent Rs.899 On HDFC Bank Card 1234 At MYNTRA On 2026-12-24", timestamp: day.timestamp(hour: 16, zone: zone)).record!)
        let csv = "Date,Narration,Withdrawal Amt.,Deposit Amt.\n24/12/2026,ECOM PUR 9876 ONLINE,899.00,\n"
        let row = StatementImporter.import(fileName: "s.csv", content: csv, accountLast4: "1234", zone: zone).records[0]
        XCTAssertEqual(repo.ingest(row), .ASKED)
        XCTAssertEqual(repo.openReviews.count, 1)
        repo.resolveReview(repo.openReviews[0].id, accept: true)
        XCTAssertEqual(repo.txns.count, 1)
        XCTAssertEqual(repo.openReviews.count, 0)
        XCTAssertEqual(repo.allTxns[0].displayName, "Myntra")
    }

    func testManualEntryAndDelete() throws {
        let repo = try makeRepo()
        repo.addManual(amountPaise: 6000, direction: .DEBIT, who: "Chai stall", timestamp: 1_766_570_400_000, category: .FOOD, note: "cash")
        let t = repo.allTxns[0]
        XCTAssertEqual(t.category, .FOOD); XCTAssertEqual(t.note, "cash")
        repo.deleteTxns([t.id])
        XCTAssertTrue(repo.txns.isEmpty)
    }

    func testBackupRoundTripAndWrongPassphrase() throws {
        let repo = try makeRepo()
        repo.ingest(SmsParser.parse(sender: "AD-HDFCBK", body: swiggy, timestamp: 1_766_570_400_000).record!)
        repo.addManual(amountPaise: 6000, direction: .DEBIT, who: "Chai stall", timestamp: 1_766_570_500_000, note: "cash")
        repo.setBudget(nil, 1_000_000)
        repo.setCategory(repo.allTxns.last!.id, .SHOPPING, applyToMerchant: true)
        let file = try Backup.export(repo, passphrase: "correct horse")
        XCTAssertEqual(file.prefix(4), Data("PLB1".utf8))
        XCTAssertThrowsError(try Backup.restore(file, passphrase: "wrong pass", into: repo))

        let other = try Repository(store: nil)
        try Backup.restore(file, passphrase: "correct horse", into: other)
        XCTAssertEqual(other.txns, repo.txns)
        XCTAssertEqual(other.records, repo.records)
        XCTAssertEqual(other.budgets, repo.budgets)
        XCTAssertEqual(other.overrides, repo.overrides)
    }

    /// A file laid out exactly like Android's Backup.kt (PBKDF2WithHmacSHA256, AES/GCM/NoPadding,
    /// JSON without the iOS-only "tk" key on records) must restore.
    func testRestoresAndroidStyleBackup() throws {
        let json = """
            {"version":1,"txns":[{"id":7,"a":45000,"d":"DEBIT","k":"PAYMENT","ch":"UPI","t":1766570400000,"cp":"SWIGGY","c":"FOOD","cl":false,"ac":"1234","r":"436512345678","tk":true,"x":false,"tp":null,"of":null,"n":null}],
             "records":[{"id":9,"tx":7,"s":"NOTIFICATION","se":"com.phonepe.app","t":1766570400000,"a":45000,"d":"DEBIT","k":"PAYMENT","ch":"UPI","r":null,"ac":null,"cp":"Swiggy","b":null,"h":"abc","raw":"Paid ₹450 to Swiggy"}],
             "overrides":[{"k":"swiggy","c":"FOOD"}],"budgets":[{"k":"ALL","p":5000000}]}
            """
        let file = try Backup.encrypt(Data(json.utf8), passphrase: "android-pass")
        let repo = try Repository(store: nil)
        try Backup.restore(file, passphrase: "android-pass", into: repo)
        XCTAssertEqual(repo.txns[7]?.counterparty, "SWIGGY")
        XCTAssertEqual(repo.records[9]?.p.source, .NOTIFICATION)
        XCTAssertEqual(repo.records[9]?.p.timeKnown, true)
        XCTAssertEqual(repo.budgets["ALL"], 5_000_000)
    }

    func testPbkdf2MatchesKnownVector() {
        // RFC 7914 §11 PBKDF2-HMAC-SHA256 test vector (P="passwd", S="salt", c=1, dkLen=64), first 32 bytes.
        let k = Backup.deriveKey("passwd", salt: Data("salt".utf8), iterations: 1)
        let hex = k.withUnsafeBytes { Data($0) }.map { String(format: "%02x", $0) }.joined()
        XCTAssertEqual(hex, "55ac046e56e3089fec1691c22544b605f94185216dde0465e68b9d57c20dacbc")
    }

    func testWipeClearsStoreAndSpool() throws {
        let repo = try makeRepo()
        let spool = Spool(dir: try Storage.spoolDirectory(base: dir))
        repo.ingest(SmsParser.parse(sender: "AD-HDFCBK", body: swiggy, timestamp: 1_766_570_400_000).record!)
        try spool.add(.init(sender: nil, text: chai, timestamp: 1))
        try repo.wipe(); spool.clear()
        XCTAssertTrue(repo.txns.isEmpty)
        XCTAssertEqual(spool.pendingCount, 0)
        XCTAssertTrue(try makeRepo().txns.isEmpty)
    }
}
