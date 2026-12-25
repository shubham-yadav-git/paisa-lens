import XCTest
@testable import PaisaLens

/// docs/specs/explain-transaction.md: the shared vectors (testdata/explain.json) and the iOS side.
@MainActor
final class ExplainTests: XCTestCase {
    let zone = TimeZone(identifier: "Asia/Kolkata")!
    let t0: Int64 = 1_796_877_000_000

    struct Vectors: Decodable {
        struct Record: Decodable {
            let source: Source, sender: String, timestamp: Int64, amountPaise: Int64, direction: Direction, kind: Kind, channel: Channel
            let ref: String?, accountLast4: String?, counterparty: String?, balancePaise: Int64?, raw: String, timeKnown: Bool
            let ai: Bool?
            var parsed: ParsedRecord {
                ParsedRecord(source: source, sender: sender, timestamp: timestamp, amountPaise: amountPaise, direction: direction, kind: kind,
                             channel: channel, ref: ref, accountLast4: accountLast4, counterparty: counterparty, balancePaise: balancePaise,
                             rawHash: rawHashOf(source, sender, timestamp, raw), raw: raw, timeKnown: timeKnown)
            }
        }
        struct Account: Decodable { let last4: String; let type: AccountType?; let nickname: String?; let mine: Bool?; let linkedTo: String? }
        struct Event: Decodable { let cardLast4: String, issuer: String, type: CardEventType, amountPaise: Int64, timestamp: Int64; let dueDay: Int64? }
        struct Action: Decodable {
            let `do`: String
            let accept: Bool?, record: Int?, category: PaisaLens.Category?, all: Bool?
            let card: String?, account: String?, throughDay: Int64?, statement: String?
        }
        struct Line: Decodable { let kind: ExplainLine.Kind; let contains: [String] }
        struct Suspect: Decodable { let record: Int; let proven: Bool; let `for`: [String]; let against: [String] }
        struct RuledOut: Decodable { let record: Int; let contains: [String] }
        struct Check: Decodable { let suspects: [Suspect]; let ruledOut: [RuledOut] }
        struct Summary: Decodable { let model: String; let shown: Bool }
        struct Case: Decodable {
            let name: String, records: [Record], subject: Int
            let accounts: [Account]?, cardEvents: [Event]?, actions: [Action]?
            let lines: [Line]?, check: Check?, summary: Summary?
        }
        let zone: String
        let now: Int64
        let cases: [Case]
    }

    private func build(_ c: Vectors.Case, zone: TimeZone, store: SQLiteStore? = nil) throws -> Repository {
        let repo = try Repository(store: store, zone: zone)
        for a in c.accounts ?? [] {
            repo.saveAccount(AccountRow(key: AccountKeys.key(a.last4), last4: a.last4, type: a.type, nickname: a.nickname,
                                        mine: a.mine ?? true, linkedTo: a.linkedTo.map(AccountKeys.key), createdAt: 0))
        }
        for (i, e) in (c.cardEvents ?? []).enumerated() {
            repo.addCardEvent(CardEvent(id: 0, cardLast4: e.cardLast4, issuer: e.issuer, type: e.type, amountPaise: e.amountPaise,
                                        minDuePaise: nil, dueDate: e.dueDay, timestamp: e.timestamp, rawHash: "event\(i)"))
        }
        for r in c.records {
            if r.ai == true { repo.addAIRead(r.parsed, unparsedId: nil) } else { repo.ingest(r.parsed) }
        }
        for a in c.actions ?? [] {
            switch a.do {
            case "answer": repo.resolveReview(try XCTUnwrap(repo.openReviews.first, "\(c.name): no question").id, accept: a.accept!)
            case "exclude": repo.setExcluded(try txn(c, a.record!, repo), true)
            case "category": repo.setCategory(try txn(c, a.record!, repo), a.category!, applyToMerchant: a.all!)
            case "forgetReasons": repo.forgetMergeReasons()
            case "link":
                var card = AccountRow(key: AccountKeys.key(a.card!), last4: a.card!, type: .DEBIT_CARD, createdAt: 0)
                card.linkedTo = AccountKeys.key(a.account!)
                repo.saveAccount(card)
            case "reconcile":
                let key = AccountKeys.key(a.account!)
                repo.addStatementImport(StatementImport(id: 0, accountKey: key, fileName: a.statement!, fromDay: a.throughDay! - 29,
                                                        toDay: a.throughDay!, openingPaise: nil, closingPaise: nil, rows: 1, skipped: 0, importedAt: 0))
                repo.markReconciled(accountKey: key, throughDay: a.throughDay!, closingPaise: nil)
            default: XCTFail("\(c.name): unknown action \(a.do)")
            }
        }
        return repo
    }

    /// The transaction now holding the case's record `i`.
    private func txn(_ c: Vectors.Case, _ i: Int, _ repo: Repository) throws -> Int64 {
        let hash = c.records[i].parsed.rawHash
        return try XCTUnwrap(repo.records.values.first { $0.p.rawHash == hash }?.txnId, "\(c.name): record \(i)")
    }

    func testSharedVectors() async throws {
        let v = try JSONDecoder().decode(Vectors.self, from: Data(contentsOf: SmarterDuplicatesTests.testdata("explain.json")))
        XCTAssertGreaterThanOrEqual(v.cases.count, 17)
        let vz = TimeZone(identifier: v.zone)!
        for c in v.cases {
            let repo = try build(c, zone: vz)
            let id = try txn(c, c.subject, repo)
            let lines = Explain.transaction(id, repo, now: v.now)
            if let want = c.lines {
                XCTAssertEqual(lines.map(\.kind), want.map(\.kind), "\(c.name): \(lines.map(\.text))")
                for (got, w) in zip(lines, want) {
                    for text in w.contains { XCTAssertTrue(got.text.contains(text), "\(c.name): \"\(got.text)\" lacks \"\(text)\"") }
                }
            }
            if let want = c.check {
                let before = repo.snapshot
                let got = repo.checkDuplicates(id, now: v.now)
                XCTAssertEqual(got.suspects.map(\.otherId), try want.suspects.map { try txn(c, $0.record, repo) }, "\(c.name): \(got)")
                XCTAssertEqual(got.ruledOut.map(\.otherId), try want.ruledOut.map { try txn(c, $0.record, repo) }, "\(c.name): \(got)")
                for (s, w) in zip(got.suspects, want.suspects) {
                    XCTAssertEqual(s.proven, w.proven, c.name)
                    for (texts, expected) in [(s.evidenceFor, w.for), (s.evidenceAgainst, w.against)] {
                        for e in expected { XCTAssertTrue(texts.contains { $0.contains(e) }, "\(c.name): \(texts) lacks \(e)") }
                    }
                    if w.against.isEmpty { XCTAssertEqual(s.evidenceAgainst, [], c.name) }
                }
                for (r, w) in zip(got.ruledOut, want.ruledOut) {
                    for text in w.contains { XCTAssertTrue(r.text.contains(text), "\(c.name): \"\(r.text)\" lacks \"\(text)\"") }
                }
                XCTAssertEqual(repo.snapshot.txns, before.txns, "\(c.name): the check changes nothing")
            }
            if let want = c.summary {
                var reader = FakeMessageReader()
                reader.summary = want.model
                let got = await ExplainSummary.make(lines, reader: reader)
                XCTAssertEqual(got, want.shown ? want.model : nil, c.name)
            }
            XCTAssertTrue(repo.indexesConsistent(), c.name)
        }
    }

    // MARK: summary

    private final class Recorder: MessageReader, @unchecked Sendable {
        var asked: [String] = []
        var answer: String?
        var fails = false
        func availability() -> AIAvailability { .available }
        func read(text: String, sender: String, timestamp: Int64) async throws -> AICandidate? { nil }
        func summarize(lines: [String]) async throws -> String? {
            asked = lines
            if fails { throw CancellationError() }
            return answer
        }
    }

    func testSummaryGetsOnlyTheLineTextsAndFailuresShowNothing() async throws {
        let repo = try Repository(store: nil, zone: zone)
        repo.ingest(sms("SWIGGY"))
        let lines = Explain.transaction(repo.allTxns[0].id, repo)
        let reader = Recorder()
        reader.answer = "You paid Swiggy from your HDFC account."
        let got = await ExplainSummary.make(lines, reader: reader)
        XCTAssertEqual(got, reader.answer)
        XCTAssertEqual(reader.asked, lines.map(\.text))
        XCTAssertFalse(reader.asked.contains { $0.contains("Sent Rs.") }, "raw messages never reach the model")
        reader.fails = true
        let failed = await ExplainSummary.make(lines, reader: reader)
        XCTAssertNil(failed)
        let off = await ExplainSummary.make(lines, reader: FakeMessageReader(state: .notSupported, summary: "Hi"))
        XCTAssertNil(off)
    }

    func testSummaryAmounts() {
        let lines = ["Bank SMS from HDFCBK · 10 Dec, 10:00 am", "Part of a monthly pattern: Netflix about ₹649, 6 times", "HDFC ••1234"]
        for good in ["Netflix, about ₹649 each month.", "Netflix charges Rs. 649.00, seen 6 times.", "Paid from HDFC 1234."] {
            XCTAssertEqual(ExplainSummary.validate(good, lines: lines), good)
        }
        for bad in ["About ₹650 a month.", "You paid ₹1,234.", "You paid 1234 rupees.", "That is 3894 in all.", "About six hundred rupees.", "About fifty rupees.", "₹6 a month.", ""] {
            XCTAssertNil(ExplainSummary.validate(bad, lines: lines), bad)
        }
        XCTAssertNil(ExplainSummary.validate(nil, lines: lines))
    }

    // MARK: actions

    private func sms(_ who: String, amount: Int64 = 450_00, minutes: Int64 = 0, account: String = "1234") -> ParsedRecord {
        let ts = t0 + minutes * 60_000
        let raw = "Sent \(who) \(amount) \(ts) \(account)"
        return ParsedRecord(source: .SMS, sender: "AD-HDFCBK", timestamp: ts, amountPaise: amount, direction: .DEBIT, channel: .UPI,
                            accountLast4: account, counterparty: who, rawHash: rawHashOf(.SMS, "AD-HDFCBK", ts, raw), raw: raw)
    }

    private func row(_ who: String, amount: Int64 = 450_00, account: String = "1234") -> ParsedRecord {
        StatementImporter.record(fileName: "hdfc.csv", desc: who, amount: amount, direction: .DEBIT, ts: t0 + 2 * 3_600_000,
                                 ref: nil, accountLast4: account, balance: nil, rowText: "\(who) \(amount)")
    }

    /// Card 7788 linked to 1234 after both copies arrived: two transactions, one payment.
    private func planted(_ repo: Repository) -> (Int64, Int64) {
        repo.ingest(sms("SHARMA STORES", account: "7788"))
        repo.ingest(row("SS RETAIL"))
        var card = AccountRow(key: AccountKeys.key("7788"), last4: "7788", type: .DEBIT_CARD, createdAt: 0)
        card.linkedTo = AccountKeys.key("1234")
        repo.saveAccount(card)
        let ids = repo.txns.keys.sorted()
        return (ids[0], ids[1])
    }

    func testCombineAndUndoRestoreEverything() throws {
        let repo = try Repository(store: nil, zone: zone)
        let (a, b) = planted(repo)
        repo.setNote(b, "lunch")
        let before = repo.snapshot
        // Combined from the newer one's screen: that one stays.
        let undo = try XCTUnwrap(repo.combine(keep: b, other: a))
        XCTAssertEqual(Array(repo.txns.keys), [b])
        XCTAssertEqual(repo.mergeReasons.values.map(\.code), [.confirmed])
        XCTAssertEqual(repo.merchantPairs.values.map(\.same), [true])
        XCTAssertTrue(Explain.transaction(b, repo).contains { $0.text == "You confirmed same payment" })
        XCTAssertTrue(repo.undoMerges(undo))
        XCTAssertEqual(repo.snapshot.txns, before.txns)
        XCTAssertEqual(repo.snapshot.records, before.records)
        XCTAssertEqual(repo.snapshot.mergeReasons, [])
        XCTAssertEqual(repo.snapshot.merchantPairs, [], "the learned answer is undone too")
        XCTAssertEqual(repo.reviews, [:])
        XCTAssertEqual(repo.checkDuplicates(b).suspects.map(\.otherId), [a])
    }

    func testDifferentPaymentsIsRemembered() throws {
        let repo = try Repository(store: nil, zone: zone)
        let (a, b) = planted(repo)
        repo.keepSeparate(a, b)
        XCTAssertEqual(repo.merchantPairs.values.map(\.same), [false])
        let again = repo.checkDuplicates(a)
        XCTAssertEqual(again.suspects, [])
        XCTAssertEqual(again.ruledOut.map(\.otherId), [b])
        XCTAssertTrue(again.ruledOut[0].text.contains("you said these are different payments"), again.ruledOut[0].text)
        XCTAssertEqual(repo.findDuplicates().found, 0)
    }

    func testOpenQuestionShowsAsSuspectWithItsReview() throws {
        let repo = try Repository(store: nil, zone: zone)
        repo.ingest(sms("SHARMA STORES"))
        repo.ingest(row("SS RETAIL"))
        let review = repo.openReviews[0]
        let check = repo.checkDuplicates(review.txnId)
        XCTAssertEqual(check.suspects.map(\.reviewId), [review.id])
        XCTAssertEqual(check.suspects[0].otherId, review.otherTxnId)
    }

    func testAIHintForASuspectWithoutAQuestion() async throws {
        let repo = try Repository(store: nil, zone: zone)
        let (a, b) = planted(repo)
        var reader = FakeMessageReader()
        reader.pairFallback = AIPairOpinion(samePayment: "yes", sameMerchant: "yes", confidence: 0.9, reason: "merchant legal name")
        let queue = AIPairQueue()
        await queue.ask(a, b, repo, reader: reader)
        XCTAssertEqual(queue.hint(b, a, repo)?.verdict, .yes)
        XCTAssertEqual(repo.txns.count, 2, "a hint merges nothing")
    }

    func testUnmergeAndDeleteKeepReasonsInStep() throws {
        let repo = try Repository(store: nil, zone: zone)
        repo.ingest(sms("SWIGGY"))
        repo.ingest(row("SWIGGY"))
        let id = repo.allTxns[0].id
        XCTAssertEqual(repo.mergeReasons.count, 1)
        let undo = try XCTUnwrap(repo.deleteTxns([id]))
        XCTAssertTrue(repo.mergeReasons.isEmpty)
        XCTAssertTrue(repo.undoDelete(undo))
        XCTAssertEqual(repo.mergeReasons.count, 1)
        // Separating the first record (the one without a reason) leaves no reason behind either.
        repo.unmerge(repo.records(of: id)[0].id)
        XCTAssertTrue(repo.mergeReasons.isEmpty)
        XCTAssertEqual(repo.txns.count, 2)
    }

    func testScanMergeRecordsItsReasonAndUndoDropsIt() throws {
        let repo = try Repository(store: nil, zone: zone)
        var a = sms("SHARMA STORES", account: "7788"), b = row("SS RETAIL")
        a.balancePaise = 9000_00
        b.balancePaise = 9000_00
        repo.ingest(a)
        repo.ingest(b)
        var card = AccountRow(key: AccountKeys.key("7788"), last4: "7788", type: .DEBIT_CARD, createdAt: 0)
        card.linkedTo = AccountKeys.key("1234")
        repo.saveAccount(card)
        let result = repo.findDuplicates()
        XCTAssertEqual(result.merged, 1)
        XCTAssertEqual(repo.mergeReasons.values.map(\.code), [.balance])
        XCTAssertTrue(repo.undoMerges(try XCTUnwrap(result.undo)))
        XCTAssertTrue(repo.mergeReasons.isEmpty)
    }

    /// Two copies of a debit and one credit: the transfer is ambiguous until they are combined.
    func testUndoOfCombineAlsoUnlinksWhatTheMergeMadeUnambiguous() throws {
        let repo = try Repository(store: nil, zone: zone)
        // Both payee names are yours, or a named payee would rule out a transfer altogether.
        repo.addSelfId(SelfId.make("SHARMA STORES")!)
        repo.addSelfId(SelfId.make("SS RETAIL")!)
        repo.ingest(sms("SHARMA STORES", account: "7788"))
        repo.ingest(row("SS RETAIL"))
        let raw = "credit 9876"
        repo.ingest(ParsedRecord(source: .SMS, sender: "AD-SBIINB", timestamp: t0 + 60_000, amountPaise: 450_00, direction: .CREDIT,
                                 accountLast4: "9876", rawHash: raw.sha256(), raw: raw))
        var card = AccountRow(key: AccountKeys.key("7788"), last4: "7788", type: .DEBIT_CARD, createdAt: 0)
        card.linkedTo = AccountKeys.key("1234")
        repo.saveAccount(card)
        let debits = repo.txns.values.filter { $0.direction == .DEBIT }.map(\.id).sorted()
        XCTAssertEqual(debits.count, 2)
        XCTAssertFalse(repo.txns.values.contains { $0.transferPeerId != nil }, "two possible partners: not linked")
        let before = repo.snapshot, reviews = repo.reviews
        let undo = try XCTUnwrap(repo.combine(keep: debits[0], other: debits[1]))
        XCTAssertNotNil(repo.txns[debits[0]]?.transferPeerId, "linked once there is one partner")
        XCTAssertTrue(repo.undoMerges(undo))
        XCTAssertEqual(repo.snapshot.txns, before.txns)
        XCTAssertEqual(repo.reviews, reviews)
    }

    func testOpenQuestionOnAProvenPairSaysSo() throws {
        let repo = try Repository(store: nil, zone: zone)
        var a = sms("SHARMA STORES", account: "7788"), b = row("SS RETAIL")
        a.balancePaise = 9000_00
        b.balancePaise = 9000_00
        repo.ingest(a)
        repo.ingest(b)
        var card = AccountRow(key: AccountKeys.key("7788"), last4: "7788", type: .DEBIT_CARD, createdAt: 0)
        card.linkedTo = AccountKeys.key("1234")
        repo.saveAccount(card)
        // Both sides edited: the scan asks instead of merging.
        for id in repo.txns.keys { repo.setNote(id, "mine") }
        XCTAssertEqual(repo.findDuplicates().found, 1)
        let suspect = try XCTUnwrap(repo.checkDuplicates(repo.openReviews[0].txnId).suspects.first)
        XCTAssertEqual(suspect.reviewId, repo.openReviews[0].id)
        XCTAssertTrue(suspect.proven)
    }

    /// A question closed by something other than the user isn't reported as the user's answer.
    func testResolvedQuestionGivesTheMatchersReason() throws {
        let repo = try Repository(store: nil, zone: zone)
        repo.ingest(sms("SWIGGY"))
        repo.ingest(sms("SWIGGY", minutes: 24 * 60))
        repo.ingest(row("SWIGGY"))
        let ids = repo.txns.keys.sorted()
        XCTAssertEqual(ids.count, 2)
        repo.keepSeparate(ids[0], ids[1])
        let text = try XCTUnwrap(repo.checkDuplicates(ids[0]).ruledOut.first?.text)
        XCTAssertTrue(text.contains("different day"), text)
        XCTAssertFalse(text.contains("you already kept"), text)
    }

    func testBankEmailIsNotCalledSmsOrNotification() throws {
        let repo = try Repository(store: nil, zone: zone)
        let parsed = try XCTUnwrap(EmailParser.parse(sender: "HDFC Bank <alerts@hdfcbank.net>", subject: "Account alert",
                                                     body: "Dear Customer, Rs.450.00 has been debited from account **1234 to VPA swiggy@ybl on 10-12-26.",
                                                     timestamp: t0))
        repo.ingest(parsed)
        let source = try XCTUnwrap(Explain.transaction(repo.allTxns[0].id, repo).first)
        XCTAssertTrue(source.text.hasPrefix("Bank email from hdfcbank.net"), source.text)
    }

    /// The record that showed two others were the same payment is separated: nothing is claimed for it.
    func testReasonWhosePartnerLeftIsWorkedOutAgain() throws {
        let repo = try Repository(store: nil, zone: zone)
        var a = sms("SWIGGY")
        a.ref = "436512340007"
        repo.ingest(a)
        var b = row("BUNDL TECHNOLOGIES")
        b.ref = "436512340007"
        repo.ingest(b)
        let note = "note swiggy"
        repo.ingest(ParsedRecord(source: .NOTIFICATION, sender: "com.phonepe.app", timestamp: t0 + 60_000, amountPaise: 450_00, direction: .DEBIT,
                                 ref: "436512340007", counterparty: "Swiggy", rawHash: note.sha256(), raw: note))
        let id = repo.allTxns[0].id
        XCTAssertEqual(repo.records(of: id).count, 3)
        let first = try XCTUnwrap(repo.records(of: id).first { $0.p.rawHash == a.rawHash })
        repo.unmerge(first.id)
        let texts = Explain.transaction(id, repo).filter { $0.kind == .mergeReason }.map(\.text)
        // Neither remaining record came over UPI.
        XCTAssertEqual(texts, ["Same reference 436512340007"])
    }

    // MARK: storage

    private func temporaryDirectory() throws -> URL {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("pl-explain-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        return dir
    }

    func testMigrationFromVersion6AndFrom0() throws {
        let dir = try temporaryDirectory()
        defer { try? FileManager.default.removeItem(at: dir) }
        // A version 6 database: everything but the new table.
        let url = dir.appendingPathComponent("v6.sqlite")
        do {
            let s = try SQLiteStore(url: url)
            let repo = try Repository(store: s, zone: zone)
            repo.ingest(sms("SWIGGY"))
            try s.exec("DROP TABLE merge_reasons")
            try s.exec("PRAGMA user_version = 6")
            s.close()
        }
        // The original app's database: only the entity tables.
        let old = dir.appendingPathComponent("v0.sqlite")
        do {
            let s = try SQLiteStore(url: old)
            for t in ["card_events", "dismissals", "deleted_hashes", "accounts", "self_ids", "reconciliations", "statement_imports",
                      "ai_records", "merchant_aliases", "merge_reasons"] { try s.exec("DROP TABLE \(t)") }
            try s.exec("PRAGMA user_version = 0")
            s.close()
        }
        for (url, existing) in [(url, 1), (old, 0)] {
            do {
                let s = try SQLiteStore(url: url)
                XCTAssertEqual(try s.userVersion(), 7)
                let repo = try Repository(store: s, zone: zone)
                XCTAssertEqual(repo.txns.count, existing, "existing rows survive")
                if existing == 0 { repo.ingest(sms("SWIGGY")) }
                repo.ingest(row("SWIGGY"))
                XCTAssertEqual(repo.mergeReasons.values.map(\.code), [.merchant])
                s.close()
            }
            let again = try Repository(store: try SQLiteStore(url: url), zone: zone)
            XCTAssertEqual(again.mergeReasons.values.map(\.code), [.merchant])
            XCTAssertNotNil(again.mergeReasons.values.first?.withHash)
            try again.wipe()
            XCTAssertTrue(try Repository(store: try SQLiteStore(url: url), zone: zone).mergeReasons.isEmpty)
        }
    }

    func testBackupCarriesMergeReasons() throws {
        let repo = try Repository(store: nil, zone: zone)
        repo.ingest(sms("SWIGGY"))
        repo.ingest(row("SWIGGY"))
        let json = try Backup.json(repo.snapshot)
        let other = try Repository(store: nil, zone: zone)
        try other.replaceAll(with: try Backup.snapshot(fromJSON: json))
        XCTAssertEqual(other.mergeReasons, repo.mergeReasons)
        let root = try XCTUnwrap(JSONSerialization.jsonObject(with: json) as? [String: Any])
        let rows = try XCTUnwrap(root["mergeReasons"] as? [[String: Any]])
        XCTAssertEqual(rows.map { $0["c"] as? String }, ["merchant"])
        XCTAssertNotNil(rows[0]["h"]); XCTAssertNotNil(rows[0]["w"]); XCTAssertNotNil(rows[0]["t"])
        // An older backup, and a code from a newer app: no reasons, not an error.
        XCTAssertTrue(try Backup.snapshot(fromJSON: Data(#"{"version":1}"#.utf8)).mergeReasons.isEmpty)
        XCTAssertTrue(try Backup.snapshot(fromJSON: Data(#"{"version":1,"mergeReasons":[{"h":"x","c":"later","t":1}]}"#.utf8)).mergeReasons.isEmpty)
    }

    /// The counted line and the summaries answer from the same predicates.
    func testCountingAgreesWithSummaries() {
        for category in PaisaLens.Category.allCases {
            for direction in Direction.allCases {
                for (excluded, notMine, kind) in [(false, false, Kind.PAYMENT), (true, false, .PAYMENT), (false, true, .PAYMENT), (true, false, .FAILED)] {
                    let v = TxnView(id: 1, amountPaise: 1, direction: direction, kind: kind, category: category, merchant: "x", timestamp: 0,
                                    excluded: excluded, notMine: notMine)
                    XCTAssertEqual(v.counting == .spending, v.isSpend)
                    XCTAssertEqual(v.counting == .refund, v.isRefund)
                    XCTAssertEqual(v.counting == .income, v.isIncome)
                    if kind == .FAILED { XCTAssertEqual(v.counting, .failed) }
                }
            }
        }
    }
}
