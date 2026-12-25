import XCTest
import SQLite3
@testable import PaisaLens

/// On-device AI for skipped messages (docs/specs/on-device-ai.md): validation of model output
/// with a fake reader, ingest, availability, storage (user_version 5), backup.
@MainActor
final class OnDeviceAITests: XCTestCase {
    let zone = TimeZone(identifier: "Asia/Kolkata")!
    /// 24 Dec 2026, 15:00 IST.
    var t0: Int64 { EpochDay.ms(EpochDay.of(year: 2026, month: 12, day: 24), hour: 15, zone: zone) }
    var dir: URL!

    override func setUp() async throws {
        dir = FileManager.default.temporaryDirectory.appendingPathComponent("pl-ai-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    }

    override func tearDown() async throws { try? FileManager.default.removeItem(at: dir) }
    var dbURL: URL { dir.appendingPathComponent("db.sqlite") }

    let debitText = "INR 1,250.00 debited from a/c XX1234 at SWIGGY BANGALORE. Ref 436512349911. Avl Bal INR 20,000.00"
    let hinglish = "Aapke khate XX1234 se Rs 450.00 kat gaye, SWIGGY ko. Ref 436512349911 -HDFC Bank"

    func cand(_ amount: String?, _ dir: String? = "DEBIT", merchant: String? = "Swiggy", acct: String? = "1234", kind: String? = "payment",
              confidence: Double = 0.6, isTxn: Bool = true) -> AICandidate {
        AICandidate(isTransaction: isTxn, amount: amount, direction: dir, merchant: merchant, date: nil, accountLast4: acct, kind: kind, confidence: confidence)
    }

    func validate(_ c: AICandidate, _ text: String, sender: String = "AD-HDFCBK", ts: Int64? = nil) -> AIValidation {
        let t = ts ?? t0
        return AIValidation.validate(c, text: text, sender: sender, timestamp: t, rawHash: rawHashOf(.SMS, sender, t, text), zone: zone, now: t0 + 86_400_000)
    }

    // MARK: validation

    func testCorrectReadAccepted() throws {
        let r = try XCTUnwrap(validate(cand("1,250.00"), debitText).record)
        XCTAssertEqual(r.amountPaise, 1_250_00)
        XCTAssertEqual(r.direction, .DEBIT)
        XCTAssertEqual(r.counterparty, "Swiggy")
        XCTAssertEqual(r.accountLast4, "1234")
        XCTAssertEqual(r.balancePaise, 20_000_00)
        XCTAssertEqual(r.ref, "436512349911")
        // Same source / sender / timestamp / raw / rawHash as the skipped message.
        XCTAssertEqual(r.source, .SMS)
        XCTAssertEqual(r.sender, "AD-HDFCBK")
        XCTAssertEqual(r.timestamp, t0)
        XCTAssertEqual(r.raw, debitText)
        XCTAssertEqual(r.rawHash, rawHashOf(.SMS, "AD-HDFCBK", t0, debitText))
        // Currency written by the model is fine.
        XCTAssertEqual(validate(cand("Rs. 1250"), debitText).record?.amountPaise, 1_250_00)
        // No space after "Rs." (very common): the number still reads.
        let tight = "Rs.450.00 debited from a/c XX1234 to SWIGGY. Rs.1,250 earlier"
        XCTAssertEqual(validate(cand("Rs.450.00"), tight).record?.amountPaise, 450_00)
        XCTAssertEqual(validate(cand("Rs.1,250"), tight).record?.amountPaise, 1_250_00)
        XCTAssertEqual(validate(cand("INR.450"), tight).record?.amountPaise, 450_00)
        XCTAssertEqual(AIValidation.preview(r, book: .empty), "₹1,250 to Swiggy · debit · ••1234 · 24 Dec")
    }

    func testInventedOrDifferentAmountRejected() {
        XCTAssertEqual(validate(cand("999.00"), debitText), .rejected(.amountNotInText), "invented")
        XCTAssertEqual(validate(cand("1,205.00"), debitText), .rejected(.amountNotInText), "close but not the text's")
        XCTAssertEqual(validate(cand("20,000.00"), debitText), .rejected(.amountNotInText), "the balance is in the text, but isn't the amount")
        XCTAssertEqual(validate(cand(nil), debitText), .rejected(.noAmount))
        XCTAssertEqual(validate(cand("abc"), debitText), .rejected(.noAmount))
        XCTAssertEqual(validate(cand("1234"), debitText), .rejected(.amountNotInText), "account digits aren't an amount")
    }

    /// "USD 11.80 spent … Avl Lmt INR 1,23,000": the only INR figure is the card limit.
    func testForeignCurrencyMessageRejected() {
        let usd = "USD 11.80 spent on HDFC Bank Card x5678 at OPENAI *CHATGPT. Avl Lmt: INR 1,23,000.00"
        XCTAssertEqual(validate(cand("1,23,000.00", merchant: "OpenAI", acct: "5678"), usd), .rejected(.amountNotInText))
        XCTAssertEqual(validate(cand("11.80", merchant: "OpenAI", acct: "5678"), usd), .rejected(.amountNotInText))
    }

    func testMerchantAndAccountNotInTextDropped() throws {
        let r = try XCTUnwrap(validate(cand("1,250.00", merchant: "Zomato", acct: "9999"), debitText).record)
        XCTAssertNil(r.counterparty)
        XCTAssertNil(r.accountLast4)
        XCTAssertNil(validate(cand("1,250.00", merchant: "SW", acct: "3499"), debitText).record?.counterparty, "under 3 characters")
        XCTAssertNil(validate(cand("1,250.00", acct: "3499"), debitText).record?.accountLast4, "digits inside the reference number")
        XCTAssertEqual(validate(cand("1,250.00", merchant: "swiggy bangalore", acct: "XX1234"), debitText).record?.counterparty, "swiggy bangalore")
    }

    func testDirectionConflictRejected() {
        let credit = "INR 5,000.00 credited to a/c XX1234 by ACME PVT LTD. Ref 436512340001"
        XCTAssertEqual(validate(cand("5,000.00", "DEBIT", merchant: "ACME", confidence: 0.99), credit), .rejected(.directionConflict))
        XCTAssertNotNil(validate(cand("5,000.00", "CREDIT", merchant: "ACME"), credit).record)
        XCTAssertEqual(validate(cand("5,000.00", nil, merchant: "ACME"), credit), .rejected(.noDirection))
    }

    func testLowConfidenceWithoutExplicitWordRejected() {
        XCTAssertEqual(validate(cand("450.00", confidence: 0.5), hinglish), .rejected(.lowConfidence))
        XCTAssertEqual(validate(cand("450.00", confidence: 0.79), hinglish), .rejected(.lowConfidence))
        XCTAssertEqual(validate(cand("450.00", confidence: 0.86), hinglish).record?.amountPaise, 450_00)
    }

    func testOtpPromoAndBalanceOnlyNeverAdded() {
        let otp = "Your OTP for txn of Rs 500.00 at AMAZON on HDFC card XX1234 is 482913. Do not share."
        let promo = "Congratulations! Get a pre-approved loan of Rs 5,00,000.00 credited instantly. Apply now bit.ly/x"
        let bal = "Avl Bal in A/c XX1234 is Rs 20,000.00 as on 24-12-26."
        let due = "Your HDFC Credit Card XX5678 statement: Total due Rs 12,000.00, payment due date 05-01-27"
        for (t, a) in [(otp, "500.00"), (promo, "5,00,000.00"), (bal, "20,000.00"), (due, "12,000.00")] {
            XCTAssertEqual(validate(cand(a, confidence: 1), t), .rejected(.nonTransactionText), t)
        }
        XCTAssertEqual(validate(cand("1,250.00", isTxn: false), debitText), .rejected(.notATransaction))
    }

    /// A pasted message: the text's own date (a different day from the paste) wins; time unknown.
    func testDateFromTextElseMessageTime() throws {
        let pasted = "INR 1,250.00 debited from a/c XX1234 on 20-12-26 at SWIGGY"
        let r = try XCTUnwrap(validate(cand("1,250.00"), pasted, sender: SmsParser.PASTE_SENDER).record)
        XCTAssertEqual(EpochDay.from(ms: r.timestamp, zone: zone), EpochDay.of(year: 2026, month: 12, day: 20))
        XCTAssertFalse(r.timeKnown)
        // A live message dated the same day keeps its receive time.
        let same = "INR 1,250.00 debited from a/c XX1234 on 24-12-26 at SWIGGY"
        XCTAssertEqual(validate(cand("1,250.00"), same).record?.timestamp, t0)
        XCTAssertEqual(validate(cand("1,250.00"), same).record?.timeKnown, true)
        // A date only the model gives is ignored.
        var c = cand("1,250.00"); c.date = "01-11-2026"
        XCTAssertEqual(validate(c, debitText).record?.timestamp, t0)
    }

    // MARK: ingest

    func testAcceptedRecordDedupesAgainstExistingSms() throws {
        let repo = try Repository(store: nil, zone: zone)
        repo.ingest(SmsParser.parse(sender: "AD-HDFCBK", body: "Sent Rs.450.00 From HDFC Bank A/C *1234 To SWIGGY On 24/12/26 Ref 436512349911", timestamp: t0).record!)
        repo.addUnparsed(sender: "AD-HDFCBK", timestamp: t0 + 120_000, body: hinglish)
        let u = try XCTUnwrap(repo.openUnparsed.first)
        let r = try XCTUnwrap(AIValidation.validate(cand("450.00", confidence: 0.9), text: u.body, sender: u.sender, timestamp: u.timestamp,
                                                    rawHash: u.rawHash, zone: zone, now: t0).record)
        let o = repo.addAIRead(r, unparsedId: u.id)
        XCTAssertNotEqual(o, .ADDED)
        XCTAssertEqual(repo.txns.count, 1, "the same payment")
        XCTAssertTrue(repo.openUnparsed.isEmpty, "handled: gone from Skipped")
        XCTAssertTrue(repo.indexesConsistent())
    }

    func testAddedRecordGetsBadgeAndStaysOnce() throws {
        let repo = try Repository(store: nil, zone: zone)
        repo.addUnparsed(sender: "AD-HDFCBK", timestamp: t0, body: hinglish)
        let u = try XCTUnwrap(repo.openUnparsed.first)
        let r = try XCTUnwrap(validate(cand("450.00", confidence: 0.9), hinglish).record)
        XCTAssertEqual(r.rawHash, u.rawHash)
        XCTAssertEqual(repo.addAIRead(r, unparsedId: u.id), .ADDED)
        let id = try XCTUnwrap(repo.allTxns.first?.id)
        XCTAssertTrue(repo.isAIRead(id))
        XCTAssertEqual(repo.addAIRead(r, unparsedId: nil), .DUPLICATE)
        XCTAssertEqual(repo.txns.count, 1)
        // Deleted: a later AI reading of the same message stays deleted (tombstone).
        repo.deleteTxns([id])
        XCTAssertEqual(repo.addAIRead(r, unparsedId: nil), .DUPLICATE)
    }

    // MARK: availability, queue

    func testAvailabilityOffHidesUI() {
        XCTAssertFalse(AppModel.showsAIActions(enabled: true, reader: FakeMessageReader(state: .notSupported)))
        XCTAssertFalse(AppModel.showsAIActions(enabled: true, reader: FakeMessageReader(state: .notEnabled)))
        XCTAssertFalse(AppModel.showsAIActions(enabled: true, reader: FakeMessageReader(state: .downloading)))
        XCTAssertFalse(AppModel.showsAIActions(enabled: false, reader: FakeMessageReader(state: .available)))
        XCTAssertTrue(AppModel.showsAIActions(enabled: true, reader: FakeMessageReader(state: .available)))
        // The real reader answers without crashing on this OS / simulator; whatever it says, the
        // UI follows it. (Recorded in the test log; no message text involved.)
        let real = AppleMessageReader().availability()
        print("PaisaLens AI availability on this device: \(real)")
        XCTAssertEqual(AppModel.showsAIActions(enabled: true, reader: AppleMessageReader()), real == .available)
    }

    func testQueueReadsSequentiallyAndValidates() async throws {
        let usd = "USD 11.80 spent on HDFC Bank Card x5678 at OPENAI. Avl Lmt: INR 1,23,000.00"
        let fake = FakeMessageReader(answers: [hinglish: cand("450.00", confidence: 0.9), usd: cand("1,23,000.00", acct: "5678")])
        let list = [UnparsedEntity(id: 1, sender: "AD-HDFCBK", timestamp: t0, body: hinglish, rawHash: "h1"),
                    UnparsedEntity(id: 2, sender: "AD-HDFCBK", timestamp: t0, body: usd, rawHash: "h2"),
                    UnparsedEntity(id: 3, sender: "AD-HDFCBK", timestamp: t0, body: "unknown", rawHash: "h3")]
        let q = AIReadQueue()
        q.readAll(list, reader: fake, zone: zone)
        XCTAssertEqual(q.progress?.total, 3)
        for _ in 0..<200 where q.isRunning { try await Task.sleep(nanoseconds: 5_000_000) }
        XCTAssertFalse(q.isRunning)
        XCTAssertNil(q.progress)
        guard case .ready(let r)? = q.results[1] else { return XCTFail("\(String(describing: q.results[1]))") }
        XCTAssertEqual(r.rawHash, "h1")
        XCTAssertEqual(q.results[2], .rejected(.amountNotInText))
        XCTAssertEqual(q.results[3], .failed)
        q.cancel()
        XCTAssertNotNil(q.results[1], "cancel keeps finished readings")
    }

    /// A reader that waits, so cancel / restart and reset can be exercised mid-read.
    struct SlowReader: MessageReader {
        let answer: AICandidate
        func availability() -> AIAvailability { .available }
        func read(text: String, sender: String, timestamp: Int64) async throws -> AICandidate? {
            try? await Task.sleep(nanoseconds: 80_000_000)
            return answer
        }
    }

    func testQueueCancelThenRestartAndReset() async throws {
        let list = [UnparsedEntity(id: 1, sender: "AD-HDFCBK", timestamp: t0, body: hinglish, rawHash: "h1"),
                    UnparsedEntity(id: 2, sender: "AD-HDFCBK", timestamp: t0, body: hinglish, rawHash: "h2")]
        let slow = SlowReader(answer: cand("450.00", confidence: 0.9))
        let q = AIReadQueue()
        q.readAll(list, reader: slow, zone: zone)
        try await Task.sleep(nanoseconds: 10_000_000)
        q.cancel()
        XCTAssertFalse(q.isRunning)
        // A new run started while the old task is still suspended in `read`.
        q.readAll(list, reader: slow, zone: zone)
        try await Task.sleep(nanoseconds: 120_000_000) // the old task resumes here
        XCTAssertTrue(q.isRunning, "the old task must not clear the new run")
        XCTAssertNotNil(q.progress)
        for _ in 0..<200 where q.isRunning { try await Task.sleep(nanoseconds: 5_000_000) }
        XCTAssertFalse(q.isRunning)
        XCTAssertEqual(q.results.count, 2)
        // Wipe / restore: nothing survives, including finished readings.
        q.reset()
        XCTAssertTrue(q.results.isEmpty)
        q.read(list[0], reader: slow, zone: zone)
        q.reset()
        try await Task.sleep(nanoseconds: 120_000_000)
        XCTAssertTrue(q.results.isEmpty, "a reading in flight at reset is dropped")
        XCTAssertFalse(q.isRunning)
    }

    func testUserTypedRecordHasNoBadge() throws {
        let repo = try Repository(store: nil, zone: zone)
        repo.addUnparsed(sender: "AD-HDFCBK", timestamp: t0, body: hinglish)
        let u = try XCTUnwrap(repo.openUnparsed.first)
        let r = ParsedRecord(source: .SMS, sender: u.sender, timestamp: u.timestamp, amountPaise: 450_00, direction: .DEBIT,
                             ref: SmsParser.ref(u.body), rawHash: u.rawHash, raw: u.body)
        XCTAssertEqual(r.ref, "436512349911")
        XCTAssertEqual(repo.addAIRead(r, unparsedId: u.id, markAI: false), .ADDED)
        XCTAssertFalse(repo.isAIRead(try XCTUnwrap(repo.allTxns.first?.id)))
        XCTAssertTrue(repo.aiRecords.isEmpty)
    }

    // MARK: storage, backup

    func testBackupRoundTripAndWipe() throws {
        let repo = try Repository(store: try SQLiteStore(url: dbURL), zone: zone)
        repo.addUnparsed(sender: "AD-HDFCBK", timestamp: t0, body: hinglish)
        let r = try XCTUnwrap(validate(cand("450.00", confidence: 0.9), hinglish).record)
        repo.addAIRead(r, unparsedId: repo.openUnparsed.first?.id, now: t0)
        let data = try Backup.json(repo.snapshot)
        let root = try XCTUnwrap(try JSONSerialization.jsonObject(with: data) as? [String: Any])
        let ai = try XCTUnwrap(root["aiRecords"] as? [[String: Any]])
        XCTAssertEqual(ai.count, 1)
        XCTAssertEqual(Set(ai[0].keys), ["h", "t"])
        let other = try Repository(store: nil, zone: zone)
        try other.replaceAll(with: try Backup.snapshot(fromJSON: data))
        XCTAssertTrue(other.isAIRead(try XCTUnwrap(other.allTxns.first?.id)), "the badge survives a restore")

        repo.detachStore()
        let again = try Repository(store: try SQLiteStore(url: dbURL), zone: zone)
        XCTAssertEqual(again.aiRecords[r.rawHash], t0)
        try again.wipe()
        XCTAssertTrue(again.aiRecords.isEmpty)
        again.detachStore()
        XCTAssertTrue(try Repository(store: try SQLiteStore(url: dbURL), zone: zone).aiRecords.isEmpty, "wipe clears ai_records")
    }

    func testMigratesVersion4And0DatabasesTo5() throws {
        for from: Int32 in [4, 0] {
            try? FileManager.default.removeItem(at: dir)
            try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
            let r = try Repository(store: try SQLiteStore(url: dbURL), zone: zone)
            r.ingest(SmsParser.parse(sender: "AD-HDFCBK", body: "Sent Rs.250.00 From HDFC Bank A/C *1234 To SWIGGY On 24/12/26 Ref 436512345678", timestamp: t0).record!)
            if from == 4 { r.markReconciled(accountKey: "acct:1234", throughDay: 20_000, closingPaise: nil) }
            r.detachStore()
            var db: OpaquePointer?
            XCTAssertEqual(sqlite3_open(dbURL.path, &db), SQLITE_OK)
            var drop = ["ai_records"]
            if from < 4 { drop += ["reconciliations", "statement_imports", "accounts", "self_ids", "dismissals", "deleted_hashes", "card_events"] }
            for t in drop { XCTAssertEqual(sqlite3_exec(db, "DROP TABLE \(t)", nil, nil, nil), SQLITE_OK) }
            XCTAssertEqual(sqlite3_exec(db, "PRAGMA user_version = \(from)", nil, nil, nil), SQLITE_OK)
            sqlite3_close(db)

            let store = try SQLiteStore(url: dbURL)
            XCTAssertEqual(try store.userVersion(), 7)
            XCTAssertEqual(SQLiteStore.schemaVersion, 7)
            let repo = try Repository(store: store, zone: zone)
            XCTAssertEqual(repo.txns.count, 1, "from \(from)")
            if from == 4 { XCTAssertNotNil(repo.reconciled("acct:1234")) }
            XCTAssertTrue(repo.aiRecords.isEmpty)
            repo.addUnparsed(sender: "AD-HDFCBK", timestamp: t0 + 1, body: hinglish)
            let u = repo.openUnparsed[0]
            let rec = try XCTUnwrap(AIValidation.validate(cand("450.00", confidence: 0.9), text: u.body, sender: u.sender, timestamp: u.timestamp,
                                                          rawHash: u.rawHash, zone: zone, now: t0).record)
            repo.addAIRead(rec, unparsedId: u.id)
            repo.detachStore()

            XCTAssertEqual(sqlite3_open(dbURL.path, &db), SQLITE_OK)
            var st: OpaquePointer?
            sqlite3_prepare_v2(db, "SELECT name FROM pragma_table_info('ai_records') ORDER BY cid", -1, &st, nil)
            var cols: [String] = []
            while sqlite3_step(st) == SQLITE_ROW { cols.append(String(cString: sqlite3_column_text(st, 0))) }
            sqlite3_finalize(st); sqlite3_close(db)
            XCTAssertEqual(cols, ["rawHash", "createdAt"])
            let again = try Repository(store: try SQLiteStore(url: dbURL), zone: zone)
            XCTAssertEqual(again.aiRecords.count, 1)
            again.detachStore()
        }
    }
}
