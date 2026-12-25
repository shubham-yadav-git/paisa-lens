import XCTest
@testable import PaisaLens

/// docs/specs/smarter-duplicates.md: the shared vectors (testdata/duplicates.json) and the iOS side.
@MainActor
final class SmarterDuplicatesTests: XCTestCase {
    let zone = TimeZone(identifier: "Asia/Kolkata")!
    let t0: Int64 = 1_796_877_000_000

    static func testdata(_ name: String) -> URL {
        URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
            .appendingPathComponent("testdata/\(name)")
    }

    struct Vectors: Decodable {
        struct Record: Decodable {
            let source: Source, sender: String, timestamp: Int64, amountPaise: Int64, direction: Direction, kind: Kind, channel: Channel
            let ref: String?, accountLast4: String?, counterparty: String?, balancePaise: Int64?, raw: String, timeKnown: Bool
            var parsed: ParsedRecord {
                ParsedRecord(source: source, sender: sender, timestamp: timestamp, amountPaise: amountPaise, direction: direction, kind: kind,
                             channel: channel, ref: ref, accountLast4: accountLast4, counterparty: counterparty, balancePaise: balancePaise,
                             rawHash: rawHashOf(source, sender, timestamp, raw), raw: raw, timeKnown: timeKnown)
            }
        }
        struct Link: Decodable { let after: Int; let card: String; let account: String }
        struct Answer: Decodable { let after: Int; let accept: Bool }
        struct Opinion: Decodable { let samePayment: String, sameMerchant: String, confidence: Double, reason: String }
        struct AI: Decodable { let a: Int; let b: Int; let opinion: Opinion }
        struct Expected: Decodable {
            let txns: Int, reviews: Int
            let found: Int?, merged: Int?
            let reviewOrder: [[Int]]?
            let hints: [String?]?
        }
        struct Case: Decodable {
            let name: String, records: [Record]
            let links: [Link]?, answers: [Answer]?, ai: [AI]?
            let scan: Bool?
            let expected: Expected
        }
        let zone: String
        let cases: [Case]
    }

    func testSharedVectors() async throws {
        let v = try JSONDecoder().decode(Vectors.self, from: Data(contentsOf: Self.testdata("duplicates.json")))
        XCTAssertGreaterThanOrEqual(v.cases.count, 27)
        let vz = TimeZone(identifier: v.zone)!
        for c in v.cases {
            let repo = try Repository(store: nil, zone: vz)
            for (i, r) in c.records.enumerated() {
                repo.ingest(r.parsed)
                for l in c.links ?? [] where l.after == i {
                    var card = AccountRow(key: AccountKeys.key(l.card), last4: l.card, type: .DEBIT_CARD, createdAt: 0)
                    card.linkedTo = AccountKeys.key(l.account)
                    repo.saveAccount(card)
                }
                for a in c.answers ?? [] where a.after == i {
                    let review = try XCTUnwrap(repo.openReviews.first, "\(c.name): no question to answer")
                    repo.resolveReview(review.id, accept: a.accept)
                }
            }
            if c.scan == true {
                let result = repo.findDuplicates()
                XCTAssertEqual(result.found, c.expected.found, "\(c.name): found")
                XCTAssertEqual(result.merged, c.expected.merged, "\(c.name): merged")
            }
            let queue = AIPairQueue()
            if let ai = c.ai {
                var reader = FakeMessageReader()
                for x in ai {
                    reader.pairAnswers[[c.records[x.a].raw, c.records[x.b].raw]] =
                        AIPairOpinion(samePayment: x.opinion.samePayment, sameMerchant: x.opinion.sameMerchant,
                                      confidence: x.opinion.confidence, reason: x.opinion.reason)
                }
                queue.run(repo, reader: reader)
                await queue.wait()
            }
            XCTAssertEqual(repo.txns.count, c.expected.txns, "\(c.name): transactions")
            XCTAssertEqual(repo.openReviews.count, c.expected.reviews, "\(c.name): questions")
            XCTAssertTrue(repo.indexesConsistent(), c.name)
            let ordered = AIPairHint.order(repo.openReviews) { queue.hint($0, repo) }
            if let want = c.expected.reviewOrder {
                let index = { (txn: Int64) in c.records.firstIndex { $0.raw == repo.records(of: txn).first?.p.raw }! }
                XCTAssertEqual(ordered.map { [index($0.otherTxnId), index($0.txnId)] }, want, "\(c.name): order")
            }
            if let want = c.expected.hints {
                XCTAssertEqual(ordered.map { queue.hint($0, repo)?.text }, want, "\(c.name): hints")
            }
        }
    }

    // MARK: alias table

    func testAliasTableIsBundledAndUnambiguous() throws {
        let shared = MerchantAliases.shared
        XCTAssertFalse(shared.isEmpty, "merchant-aliases.json is in the app bundle")
        let bundled = try XCTUnwrap(Bundle.main.url(forResource: "merchant-aliases", withExtension: "json"))
        XCTAssertEqual(try Data(contentsOf: bundled), try Data(contentsOf: Self.testdata("merchant-aliases.json")))
        var seen: [String: String] = [:]
        for b in try XCTUnwrap(shared.file).brands {
            for n in b.names + b.prefixes {
                let key = shared.tokens(n).joined(separator: " ")
                XCTAssertEqual(seen[key] ?? b.brand, b.brand, "\(n) names two brands")
                seen[key] = b.brand
                XCTAssertFalse(shared.identity(n).gatewayOnly, "\(n) is a gateway")
                XCTAssertEqual(shared.identity(n).brand, b.brand, n)
            }
            for h in b.upi { XCTAssertEqual(shared.identity("\(h)@ybl").brand, b.brand, h) }
        }
    }

    func testBrandsAreMatchedByWholeWordsAndGatewaysAreNeutral() {
        let a = MerchantAliases.shared
        for (name, brand) in [("ANI Technologies Pvt Ltd", "Ola"), ("BUNDL TECHNOLOGIES PRIVATE LIM", "Swiggy"), ("Grofers India", "Blinkit"),
                              ("KIRANAKART TECHNOLOGIES", "Zepto"), ("zomato-order@hdfcbank", "Zomato"), ("PAYU*SWIGGY", "Swiggy")] {
            XCTAssertEqual(a.identity(name).brand, brand, name)
        }
        for name in ["Motorola", "Olam Agro", "Anil Kumar", "Jiomart Kirana", "paytmqr281005@paytm", "uberto@okaxis"] {
            XCTAssertNil(a.identity(name).brand, name)
        }
        for name in ["BillDesk", "Razorpay Software Private Limited", "PayU Payments", "Paytm Payments Gateway", "PG", "CCAvenue"] {
            XCTAssertTrue(a.identity(name).gatewayOnly, name)
            XCTAssertEqual(a.similarity(name, name), 0, name)
            XCTAssertNil(a.pairKey(name, "Sharma Stores"), "a gateway is never learned: \(name)")
        }
        XCTAssertFalse(a.identity("Sunshine PG").gatewayOnly)
    }

    func testRefFamilies() {
        XCTAssertEqual(RefFamily.of("436512345000"), .rrn)
        XCTAssertEqual(RefFamily.of("T2612012115123456789"), .phonepe)
        XCTAssertEqual(RefFamily.of("A1B2C3"), .auth)
        XCTAssertEqual(RefFamily.of("HDFCN52026121012345"), .other)
        XCTAssertFalse(RefFamily.conflicts("436512345000", "A1B2C3"))
        XCTAssertTrue(RefFamily.conflicts("436512345000", "436598765432"))
        XCTAssertTrue(RefFamily.conflicts("436512345000", "HDFCN52026121012345"), "unknown kinds stay strict")
    }

    // MARK: AI

    func testAIOnlyShowsClaimsTheRecordsSupport() {
        func side(_ merchant: String?, _ ref: String? = nil) -> PairSide {
            PairSide(text: "x", amountPaise: 1, timestamp: t0, timeKnown: true, merchant: merchant, ref: ref)
        }
        func hint(_ same: String, _ reason: String, _ a: PairSide, _ b: PairSide, _ confidence: Double = 0.9) -> AIPairHint {
            AIPairHint(AIPairOpinion(samePayment: same, sameMerchant: same, confidence: confidence, reason: reason), a, b)
        }
        XCTAssertNil(hint("yes", "merchant legal name", side(nil), side("Swiggy")).reason)
        XCTAssertNil(hint("yes", "same reference", side("A", "1"), side("B", "2")).reason)
        XCTAssertNil(hint("yes", "because I say so", side("A"), side("B")).reason)
        XCTAssertNil(hint("yes", "gateway only", side("A"), side("B")).reason)
        XCTAssertEqual(hint("yes", "gateway only", side("Razorpay"), side("B")).reason, .gatewayOnly)
        XCTAssertNil(hint("yes", "same merchant name", side("A"), side("B"), 0.2).text, "not sure enough")
        XCTAssertNil(hint("maybe", "unsure", side("A"), side("B")).text)
    }

    func testAIQueueUnavailableCancelledAndReset() async throws {
        let repo = try Repository(store: nil, zone: zone)
        repo.ingest(sms("SHARMA STORES"))
        repo.ingest(row("UPI-SS RETAIL-PAYMENT"))
        XCTAssertEqual(repo.openReviews.count, 1)
        let yes = AIPairOpinion(samePayment: "yes", sameMerchant: "yes", confidence: 1, reason: "unsure")
        let queue = AIPairQueue()
        queue.run(repo, reader: FakeMessageReader(state: .notSupported, pairFallback: yes))
        XCTAssertFalse(queue.isRunning)
        queue.run(repo, reader: FakeMessageReader(pairFallback: yes))
        queue.cancel()
        await queue.wait()
        XCTAssertFalse(queue.isRunning)
        XCTAssertTrue(queue.hints.isEmpty)
        queue.reset()
        queue.run(repo, reader: FakeMessageReader(pairFallback: yes))
        await queue.wait()
        XCTAssertEqual(queue.hint(repo.openReviews[0], repo)?.verdict, .yes)
        XCTAssertEqual(repo.txns.count, 2, "a certain yes still merges nothing")
        queue.reset()
        XCTAssertTrue(queue.hints.isEmpty)
    }

    // MARK: merging, undo, unmerge

    func sms(_ who: String, _ ts: Int64? = nil, acct: String = "1234", balance: Int64? = nil) -> ParsedRecord {
        let at = ts ?? t0
        let raw = "sms \(who) \(at) \(acct)"
        return ParsedRecord(source: .SMS, sender: "AD-HDFCBK", timestamp: at, amountPaise: 500_00, direction: .DEBIT, channel: .UPI,
                            accountLast4: acct, counterparty: who, balancePaise: balance, rawHash: rawHashOf(.SMS, "AD-HDFCBK", at, raw), raw: raw)
    }

    func row(_ narration: String, balance: Int64? = nil) -> ParsedRecord {
        StatementImporter.record(fileName: "a.csv", desc: narration, amount: 500_00, direction: .DEBIT, ts: t0, ref: nil,
                                 accountLast4: "1234", balance: balance, rowText: narration)
    }

    func linkCard(_ repo: Repository) {
        var card = AccountRow(key: AccountKeys.key("7788"), last4: "7788", type: .DEBIT_CARD, createdAt: 0)
        card.linkedTo = AccountKeys.key("1234")
        repo.saveAccount(card)
    }

    func testScanMergeKeepsEditsAndUndoPutsBothBack() throws {
        let repo = try Repository(store: nil, zone: zone)
        repo.ingest(sms("BLUE TOKAI", acct: "7788", balance: 4000_00))
        repo.ingest(row("UPI-BLUE TOKAI-PAYMENT", balance: 4000_00))
        let ids = repo.txns.keys.sorted()
        XCTAssertEqual(ids.count, 2)
        repo.setNote(ids[1], "coffee")
        repo.setCategory(ids[1], .FOOD, applyToMerchant: false)
        linkCard(repo)
        let before = repo.snapshot
        let result = repo.findDuplicates()
        XCTAssertEqual(result.merged, 1)
        let merged = try XCTUnwrap(repo.allTxns.first)
        XCTAssertEqual(repo.txns.count, 1)
        XCTAssertEqual(merged.note, "coffee")
        XCTAssertEqual(merged.category, .FOOD)
        XCTAssertTrue(merged.categoryLocked)
        XCTAssertTrue(repo.undoMerges(try XCTUnwrap(result.undo)))
        XCTAssertEqual(repo.snapshot.txns, before.txns)
        XCTAssertEqual(repo.snapshot.records, before.records)
        XCTAssertTrue(repo.indexesConsistent())
        let again = repo.findDuplicates()
        XCTAssertEqual(again.merged + again.found, 0, "an undone merge stays undone")
    }

    func testSeparatedRecordsAreNotMergedOrAskedAgain() throws {
        let repo = try Repository(store: nil, zone: zone)
        repo.ingest(sms("BLUE TOKAI", balance: 4000_00))
        XCTAssertEqual(repo.ingest(row("UPI-BLUE TOKAI-PAYMENT", balance: 4000_00)), .MERGED)
        repo.unmerge(repo.records(of: repo.allTxns[0].id).last!.id)
        XCTAssertEqual(repo.txns.count, 2)
        let result = repo.findDuplicates()
        XCTAssertEqual(result.merged + result.found, 0)
        XCTAssertEqual(repo.txns.count, 2)
    }

    func testDeletedPaymentDoesNotSwallowIdenticalRows() throws {
        let repo = try Repository(store: nil, zone: zone)
        repo.ingest(sms("CHAI POINT"))
        repo.ingest(sms("CHAI POINT", t0 + 45 * 60_000))
        repo.deleteTxns([repo.allTxns[0].id, repo.allTxns[1].id])
        repo.ingest(row("UPI-CHAI POINT-PAYMENT"))
        XCTAssertEqual(repo.txns.count, 1, "two identical ghosts are ambiguous: the row is added, as before")
    }

    /// The scan's own copy isn't counted as another movement: two chain-proven payments aren't asked.
    func testScanChainCountsTheComparedTransactionOnce() throws {
        let repo = try Repository(store: nil, zone: zone)
        func other(_ who: String, _ offset: Int64, _ amount: Int64, _ balance: Int64) -> ParsedRecord {
            var r = sms(who, t0 + offset * 60_000, balance: balance)
            r.amountPaise = amount
            return r
        }
        repo.ingest(other("BESCOM", -60, 100_00, 10_000_00))
        repo.ingest(sms("SHARMA STORES"))
        var second = sms("SS RETAIL", t0 + 2 * 60_000)
        second.source = .NOTIFICATION
        repo.ingest(second)
        XCTAssertEqual(repo.txns.count, 2, "no balance after yet: merged by name-less score")
        repo.unmerge(repo.records(of: repo.allTxns.first { $0.amountPaise == 500_00 }!.id).last!.id)
        repo.ingest(other("JIO", 60, 200_00, 8_800_00))
        var copy = repo.snapshot
        copy.merchantPairs = []
        try repo.replaceAll(with: copy) // drops the "separated" marker: the scan looks afresh
        let result = repo.findDuplicates()
        XCTAssertEqual(result.found + result.merged, 0)
    }

    /// 3,000 messages with balances, then their statement: the balance chain stays cheap.
    func testStatementOverALongHistoryWithBalancesIsFast() throws {
        let repo = try Repository(store: nil, zone: zone)
        var balance: Int64 = 90_000_000_00
        var messages: [ParsedRecord] = [], rows: [ParsedRecord] = []
        for i in 0..<3000 {
            let ts = t0 - Int64(3000 - i) * 3 * 3_600_000
            let amount = Int64(100 + (i * 37) % 4000) * 100
            balance -= amount
            var m = sms("SWIGGY", ts, balance: i % 3 == 0 ? balance : nil)
            m.amountPaise = amount
            messages.append(m)
            rows.append(StatementImporter.record(fileName: "a.csv", desc: "UPI-SWIGGY-\(i)", amount: amount, direction: .DEBIT, ts: ts,
                                                 ref: nil, accountLast4: "1234", balance: nil, rowText: "row \(i)"))
        }
        repo.ingestAll(messages)
        let start = Date()
        repo.ingestAll(rows)
        let ms = Date().timeIntervalSince(start) * 1000
        print("statement over history: \(Int(ms)) ms")
        XCTAssertLessThan(ms, 2500)
        XCTAssertEqual(repo.txns.count, 3000)
    }

    // MARK: storage

    func testMigrationFromVersion5AndPersistence() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("pl-dup-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        let url = dir.appendingPathComponent("db.sqlite")
        do {
            // A version 5 database: everything but the new table.
            let s = try SQLiteStore(url: url)
            try s.exec("DROP TABLE merchant_aliases")
            try s.exec("PRAGMA user_version = 5")
            s.close()
        }
        do {
            let s = try SQLiteStore(url: url)
            XCTAssertEqual(try s.userVersion(), 7)
            let repo = try Repository(store: s, zone: zone)
            repo.ingest(sms("SHARMA STORES"))
            repo.ingest(row("UPI-SS RETAIL-PAYMENT"))
            repo.resolveReview(repo.openReviews[0].id, accept: true)
            XCTAssertEqual(repo.merchantPairs.values.map(\.same), [true])
            s.close()
        }
        let again = try Repository(store: try SQLiteStore(url: url), zone: zone)
        XCTAssertEqual(again.merchantPairs.values.map(\.a), ["sharmastores"])
        try again.wipe()
        XCTAssertTrue(try Repository(store: try SQLiteStore(url: url), zone: zone).merchantPairs.isEmpty)
    }

    func testBackupCarriesMerchantPairs() throws {
        let repo = try Repository(store: nil, zone: zone)
        repo.ingest(sms("SHARMA STORES"))
        repo.ingest(row("UPI-SS RETAIL-PAYMENT"))
        repo.resolveReview(repo.openReviews[0].id, accept: false)
        let json = try Backup.json(repo.snapshot)
        let other = try Repository(store: nil, zone: zone)
        try other.replaceAll(with: try Backup.snapshot(fromJSON: json))
        XCTAssertEqual(other.merchantPairs, repo.merchantPairs)
        let pair = try XCTUnwrap(other.merchantPairs.values.first)
        XCTAssertFalse(pair.same, "a \"no\" must not restore as a \"yes\"")
        XCTAssertEqual(pair.amountPaise, 500_00)
        // The shape the spec names, without the flag: a confirmed pair. No key at all: none.
        let bare = try Backup.snapshot(fromJSON: Data(#"{"version":1,"merchantAliases":[{"a":"x1","b":"y1","t":5}]}"#.utf8))
        XCTAssertEqual(bare.merchantPairs, [MerchantPair(a: "x1", b: "y1", createdAt: 5)])
        XCTAssertTrue(try Backup.snapshot(fromJSON: Data(#"{"version":1}"#.utf8)).merchantPairs.isEmpty)
    }
}
