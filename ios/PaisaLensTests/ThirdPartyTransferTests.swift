import XCTest
@testable import PaisaLens

/// Third-party names block automatic own-transfer links (docs/specs/my-accounts.md §5a).
@MainActor
final class ThirdPartyTransferTests: XCTestCase {
    let zone = TimeZone(identifier: "Asia/Kolkata")!
    let t0: Int64 = 1_766_570_400_000
    let min: Int64 = 60_000
    let day: Int64 = 86_400_000
    var dir: URL!

    override func setUp() async throws {
        dir = FileManager.default.temporaryDirectory.appendingPathComponent("pl-3p-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    }

    override func tearDown() async throws { try? FileManager.default.removeItem(at: dir) }

    func memRepo() throws -> Repository { try Repository(store: nil, zone: zone) }

    func rec(_ amount: Int64, _ d: Direction, _ ts: Int64, acct: String, who: String? = nil, source: Source = .SMS, ref: String? = nil) -> ParsedRecord {
        let text = "\(d == .DEBIT ? "Debited" : "Credited") Rs.\(amount / 100) A/c XX\(acct) \(who ?? "") at \(ts)"
        return ParsedRecord(source: source, sender: "AD-HDFCBK", timestamp: ts, amountPaise: amount, direction: d, kind: .PAYMENT, channel: .UPI,
                            ref: ref, accountLast4: acct, counterparty: who, rawHash: rawHashOf(source, "AD-HDFCBK", ts, text), raw: text,
                            timeKnown: source != .STATEMENT)
    }

    /// Both accounts are known before the pair arrives.
    func seed(_ repo: Repository) {
        repo.ingest(rec(11_00, .DEBIT, t0 - 20 * day, acct: "1111"))
        repo.ingest(rec(22_00, .DEBIT, t0 - 20 * day, acct: "2222"))
    }

    func links(_ repo: Repository) -> Int { repo.allTxns.filter { $0.transferPeerId != nil }.count }
    func txn(_ repo: Repository, _ amount: Int64, _ d: Direction) -> TxnEntity { repo.allTxns.first { $0.amountPaise == amount && $0.direction == d }! }

    // MARK: evidence

    func testWhatCountsAsAName() {
        for x in ["UPI", "NEFT TRF", "State Bank of India", "HDFC Bank", "Kotak Mahindra Bank 3531", "A/c XX2459", "IMPS OUT 436500001111",
                  "Self Transfer", "FT FROM OWN ACCOUNT ****1234"] {
            XCTAssertFalse(AccountRules.isRealName(x), x)
        }
        for x in ["ANKIT TIWARI", "NIRAJ YADAV", "Policy Insurance Brokers", "ankit@okaxis", "HDFC Ergo"] {
            XCTAssertTrue(AccountRules.isRealName(x), x)
        }
    }

    func testEvidencePerSide() throws {
        let repo = try memRepo()
        seed(repo)
        repo.addSelfId(SelfId.make("SHUBHAM YADAV")!)
        func of(_ who: String?) -> AccountRules.TransferEvidence {
            AccountRules.transferEvidence(.init(rec(100, .DEBIT, t0, acct: "1111", who: who)), other: "2222", book: repo.book)
        }
        XCTAssertEqual(of(nil), .none)
        XCTAssertEqual(of("HDFC Bank"), .none)
        XCTAssertEqual(of("NIRAJ YADAV"), .thirdParty)
        XCTAssertEqual(of("Shubham Yadav"), .ownAccount)
        XCTAssertEqual(of("Self transfer to Kotak Mahindra Bank XX2222"), .ownAccount)
        XCTAssertEqual(of("TRANSFER TO XXXX2222"), .ownAccount)
    }

    // MARK: linking and asking

    func testReceivedFromOnePaidToAnotherIsNotATransfer() throws {
        for source in [Source.STATEMENT, .SMS] {
            let repo = try memRepo()
            seed(repo)
            repo.ingest(rec(500_00, .CREDIT, t0, acct: "1111", who: "ANKIT TIWARI", source: source))
            repo.ingest(rec(500_00, .DEBIT, t0 + min, acct: "2222", who: "NIRAJ YADAV", source: source))
            XCTAssertEqual(links(repo), 0)
            XCTAssertTrue(repo.openReviews.isEmpty, "no question either")
            XCTAssertNotEqual(txn(repo, 500_00, .DEBIT).category, .TRANSFER)
            XCTAssertEqual(txn(repo, 500_00, .CREDIT).category, .INCOME)
        }
    }

    func testNoQuestionWhenOneAccountIsNotMine() throws {
        let repo = try memRepo()
        seed(repo)
        repo.saveAccount(AccountRow(key: AccountKeys.key("2222"), last4: "2222", mine: false, createdAt: t0))
        repo.ingest(rec(500_00, .DEBIT, t0, acct: "1111", who: "NIRAJ YADAV"))
        XCTAssertEqual(repo.ingest(rec(500_00, .CREDIT, t0 + min, acct: "2222")), .ADDED)
        XCTAssertTrue(repo.openReviews.isEmpty)
    }

    func testNamelessPairAndOwnNameStillLink() throws {
        let repo = try memRepo()
        seed(repo)
        repo.ingest(rec(500_00, .DEBIT, t0, acct: "1111"))
        repo.ingest(rec(500_00, .CREDIT, t0 + min, acct: "2222"))
        XCTAssertEqual(links(repo), 2)

        repo.ingest(rec(700_00, .DEBIT, t0 + day, acct: "1111", who: "SHUBHAM YADAV"))
        repo.ingest(rec(700_00, .CREDIT, t0 + day + min, acct: "2222", who: "Shubham Yadav"))
        XCTAssertEqual(links(repo), 2, "not yet known as your name")
        repo.addSelfId(SelfId.make("SHUBHAM YADAV")!)
        XCTAssertEqual(links(repo), 4)
        repo.removeSelfId("SHUBHAM YADAV")
        XCTAssertEqual(links(repo), 2, "nothing else shows it was yours")
    }

    func testSelfTransferRowLinksWithItsCredit() throws {
        let repo = try memRepo()
        seed(repo)
        repo.ingest(rec(900_00, .DEBIT, t0, acct: "1111", who: "Self transfer to Kotak Mahindra Bank XX2222", source: .STATEMENT))
        repo.ingest(rec(900_00, .CREDIT, t0, acct: "2222", who: "ASHA SINGH"))
        XCTAssertEqual(links(repo), 2)
    }

    func testBankNameOfAnotherSideDoesNotFreeAThirdParty() throws {
        let repo = try memRepo()
        seed(repo)
        repo.ingest(rec(500_00, .DEBIT, t0, acct: "1111", who: "NIRAJ YADAV"))
        repo.ingest(rec(500_00, .CREDIT, t0 + min, acct: "2222"))
        XCTAssertEqual(links(repo), 0)
        XCTAssertTrue(repo.openReviews.isEmpty)
    }

    // MARK: Google Pay

    func gpay() throws -> [ParsedRecord] {
        let url = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent()
            .deletingLastPathComponent().appendingPathComponent("testdata/gpay-statement.txt")
        return PdfStatementParser.parse(fileName: "gpay.pdf", text: try String(contentsOf: url, encoding: .utf8), accountLast4: nil, zone: zone).records
    }

    func testGooglePayBesideSameAmountsElsewhereLinksNothing() throws {
        let repo = try memRepo()
        let rows = try gpay().filter { !$0.counterparty!.hasPrefix("Self") }
        XCTAssertEqual(rows.count, 3)
        // The same amount the other way, on the other account, naming someone else.
        let others = rows.enumerated().map { i, r in
            rec(r.amountPaise, r.direction.opposite, r.timestamp, acct: r.accountLast4 == "1111" ? "2222" : "1111",
                who: "PERSON \(["ONE", "TWO", "THREE"][i])", source: .STATEMENT)
        }
        _ = repo.ingestAll(rows + others)
        XCTAssertEqual(repo.txns.count, 6)
        XCTAssertEqual(links(repo), 0)
        XCTAssertTrue(repo.openReviews.isEmpty)
    }

    func testGooglePaySelfTransferLinks() throws {
        let repo = try memRepo()
        let selfRow = try XCTUnwrap(gpay().first { $0.counterparty!.hasPrefix("Self") })
        _ = repo.ingestAll(try gpay() + [rec(selfRow.amountPaise, .CREDIT, selfRow.timestamp + min, acct: "2222")])
        XCTAssertEqual(links(repo), 2)
    }

    /// A linked SMS pair loses its link when the app statement says who was paid.
    func testNameLearnedLaterUnlinks() throws {
        let repo = try memRepo()
        seed(repo)
        repo.ingest(rec(500_00, .DEBIT, t0, acct: "1111"))
        repo.ingest(rec(500_00, .CREDIT, t0 + min, acct: "2222"))
        XCTAssertEqual(links(repo), 2)
        XCTAssertEqual(repo.ingest(rec(500_00, .DEBIT, t0, acct: "1111", who: "NIRAJ YADAV", source: .STATEMENT)), .ASKED)
        repo.resolveReview(repo.openReviews[0].id, accept: true)
        XCTAssertEqual(links(repo), 0)
        XCTAssertNotEqual(txn(repo, 500_00, .DEBIT).category, .TRANSFER)
        XCTAssertEqual(txn(repo, 500_00, .CREDIT).category, .INCOME)
    }

    // MARK: upgrade

    func testUpgradeRemovesWrongLinksAndKeepsConfirmedOnes() throws {
        let url = dir.appendingPathComponent("db.sqlite")
        var repo: Repository? = try Repository(store: try SQLiteStore(url: url), zone: zone)
        seed(repo!)
        // A wrong link, a confirmed one, a wrong open question, one with a shared reference.
        for (i, amount) in [Int64(500_00), 600_00, 800_00].enumerated() {
            repo!.ingest(rec(amount, .DEBIT, t0 + Int64(i) * day, acct: "1111", who: "NIRAJ YADAV"))
            repo!.ingest(rec(amount, .CREDIT, t0 + Int64(i) * day + min, acct: "2222", who: "ANKIT TIWARI"))
        }
        repo!.ingest(rec(950_00, .DEBIT, t0 + 5 * day, acct: "1111", who: "NIRAJ YADAV", ref: "436512345678"))
        repo!.ingest(rec(950_00, .CREDIT, t0 + 5 * day + min, acct: "2222", who: "ANKIT TIWARI", ref: "436512345678"))
        XCTAssertEqual(links(repo!), 2, "only the shared reference")
        let ids = [500_00, 600_00, 800_00].map { (txn(repo!, $0, .DEBIT).id, txn(repo!, $0, .CREDIT).id) }
        repo!.detachStore()
        repo = nil

        // What rules version 1 left behind.
        let store = try SQLiteStore(url: url)
        let stored = Dictionary(uniqueKeysWithValues: try store.all("txn", as: TxnEntity.self).map { ($0.id, $0) })
        for (d, c) in ids.prefix(2) {
            var x = stored[d]!, y = stored[c]!
            x.transferPeerId = c; y.transferPeerId = d; x.category = .TRANSFER; y.category = .TRANSFER
            try store.put("txn", id: x.id, x); try store.put("txn", id: y.id, y)
        }
        try store.put("review", id: 1, ReviewEntity(id: 1, txnId: ids[1].1, otherTxnId: ids[1].0, asTransfer: true, score: 60, resolved: true))
        try store.put("review", id: 2, ReviewEntity(id: 2, txnId: ids[2].1, otherTxnId: ids[2].0, asTransfer: true, score: 60))
        try store.setValue(Repository.RULES_KEY, 1)
        store.close()

        let after = try Repository(store: try SQLiteStore(url: url), zone: zone)
        let wrong = txn(after, 500_00, .DEBIT)
        XCTAssertNil(wrong.transferPeerId)
        XCTAssertNil(txn(after, 500_00, .CREDIT).transferPeerId)
        XCTAssertNotEqual(wrong.category, .TRANSFER)
        XCTAssertEqual(txn(after, 500_00, .CREDIT).category, .INCOME)
        XCTAssertFalse(Explain.transaction(wrong.id, after).contains { $0.text.lowercased().contains("transfer") })
        XCTAssertEqual(txn(after, 600_00, .DEBIT).category, .TRANSFER, "you confirmed it")
        XCTAssertNotNil(txn(after, 600_00, .DEBIT).transferPeerId)
        XCTAssertNotNil(txn(after, 950_00, .DEBIT).transferPeerId, "shared reference")
        XCTAssertTrue(after.openReviews.isEmpty)
        XCTAssertTrue(after.indexesConsistent())
    }

    func testCardBillLinkSurvives() throws {
        let repo = try memRepo()
        repo.addCardEvent(CardEvent(cardLast4: "4002", issuer: "ICICI", type: .STATEMENT, amountPaise: 10_000_00,
                                    dueDate: EpochDay.from(ms: t0, zone: zone) + 15, timestamp: t0 - day, rawHash: "s"))
        repo.ingest(rec(10_000_00, .DEBIT, t0, acct: "1111", who: "BILLDESK"))
        repo.ingest(rec(10_000_00, .CREDIT, t0 + min, acct: "4002"))
        repo.recomputeAccountRules()
        XCTAssertEqual(links(repo), 2)
        XCTAssertEqual(txn(repo, 10_000_00, .DEBIT).category, .CARD_BILL)
    }

    func testSelfIdSuggestionsIgnoreDifferentParties() throws {
        let repo = try memRepo()
        seed(repo)
        repo.ingest(rec(500_00, .DEBIT, t0, acct: "1111", who: "niraj@okaxis"))
        repo.ingest(rec(500_00, .CREDIT, t0 + min, acct: "2222", who: "ankit@ybl"))
        XCTAssertEqual(AccountRules.suggestSelfIds(txns: Array(repo.txns.values), records: { repo.records(of: $0).map(\.p) }, book: repo.book), [])
    }
}

/// Payment-app CSV exports name the account on every row (PhonePe "XXXXXXXX3531").
@MainActor
final class StatementAccountColumnTests: XCTestCase {
    let zone = TimeZone(identifier: "Asia/Kolkata")!
    let csv = """
    Date,Time,Transaction Details,Transaction ID,UTR No.,Type,Account,Amount
    2026-11-02,20:21,Paid to RAVI KUMAR,T2611022021000000000001,612345678901,Debit,XXXXXXXX1111,450.00
    2026-11-02,20:40,Received from ASHA SINGH,T2611022040000000000002,612345678902,Credit,XXXXXXXX2222,450.00
    2026-11-03,09:05,Paid to NIRAJ YADAV,T2611030905000000000003,612345678903,Debit,XXXXXXXX2222,1200.00
    2026-11-04,18:00,Received from ANKIT TIWARI,T2611041800000000000004,612345678904,Credit,XXXXXXXX1111,300.00
    """

    func parse(_ text: String, account: String? = nil) -> [ParsedRecord] {
        StatementImporter.import(fileName: "phonepe.csv", content: text, accountLast4: account, zone: zone).records
    }

    func testEachRowTakesItsAccount() {
        XCTAssertEqual(parse(csv).map(\.accountLast4), ["1111", "2222", "2222", "1111"])
        XCTAssertEqual(parse(csv, account: "9999").map(\.accountLast4), ["1111", "2222", "2222", "1111"], "the row wins")
        // Found by its contents when the header says something else.
        XCTAssertEqual(parse(csv.replacingOccurrences(of: ",Account,", with: ",Instrument,")).map(\.accountLast4), ["1111", "2222", "2222", "1111"])
    }

    func testImportHasNoTransfersAndReimportAddsNothing() throws {
        let repo = try Repository(store: nil, zone: zone)
        _ = repo.ingestAll(parse(csv))
        XCTAssertEqual(repo.txns.count, 4)
        XCTAssertFalse(repo.allTxns.contains { $0.category == .TRANSFER || $0.transferPeerId != nil })
        XCTAssertTrue(repo.openReviews.isEmpty)
        XCTAssertEqual(repo.ingestAll(parse(csv))[.DUPLICATE], 4)
    }

    /// Rows imported before the account column was read have no account and were stored as
    /// transfers. The upgrade puts them back, and importing the file again adds nothing.
    func testUpgradeRecategorisesOldRowsAndReimportAddsNothing() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("pl-csv-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        let url = dir.appendingPathComponent("db.sqlite")
        var repo: Repository? = try Repository(store: try SQLiteStore(url: url), zone: zone)
        for l4 in ["1111", "2222"] { repo!.saveAccount(AccountRow(key: AccountKeys.key(l4), last4: l4, type: .SAVINGS, createdAt: 0)) }
        // As the old importer made them: no account, and none in the row's hash.
        _ = repo!.ingestAll(parse(csv).map { r in
            var x = r
            x.accountLast4 = nil
            x.rawHash = rawHashOf(.STATEMENT, "", r.timestamp, r.raw.lowercased())
            return x
        })
        repo!.detachStore()
        repo = nil

        let store = try SQLiteStore(url: url)
        for var t in try store.all("txn", as: TxnEntity.self) {
            t.category = .TRANSFER
            try store.put("txn", id: t.id, t)
        }
        try store.setValue(Repository.RULES_KEY, 1)
        store.close()

        let after = try Repository(store: try SQLiteStore(url: url), zone: zone)
        XCTAssertEqual(after.txns.count, 4)
        XCTAssertTrue(after.allTxns.allSatisfy { $0.accountLast4 == nil && $0.category != .TRANSFER }, "\(after.allTxns.map(\.category))")
        XCTAssertTrue(after.allTxns.filter { $0.direction == .CREDIT }.allSatisfy { $0.category == .INCOME })
        for t in after.allTxns {
            XCTAssertFalse(Explain.transaction(t.id, after).contains { $0.text.lowercased().contains("transfer") })
        }
        XCTAssertEqual(after.ingestAll(parse(csv))[.DUPLICATE], 4)
        XCTAssertEqual(after.txns.count, 4)
    }

    func testOnlyTransferContextNamesAnotherAccount() throws {
        let repo = try Repository(store: nil, zone: zone)
        for l4 in ["1111", "2222"] { repo.saveAccount(AccountRow(key: AccountKeys.key(l4), last4: l4, type: .SAVINGS, createdAt: 0)) }
        func named(_ raw: String, _ counterparty: [String] = []) -> String? {
            AccountRules.namedAccount([(raw, true)], counterparties: counterparty, own: nil, book: repo.book)?.last4
        }
        XCTAssertEqual(named("IMPS TRANSFER TO XXXX2222 REF 1"), "2222")
        XCTAssertEqual(named("NEFT/XX2222/ref"), "2222")
        XCTAssertEqual(named("row", ["Self transfer to Kotak Mahindra Bank XX2222"]), "2222")
        XCTAssertNil(named("2026-11-02,Paid to RAM,Debit,XXXXXXXX2222,450.00"), "a cell of its own")
        XCTAssertNil(named("2026-11-02,Paid to RAM,Kotak Bank XX2222,450.00"), "'to' is in another cell")
        XCTAssertNil(named("Paid to RAVI by State Bank of India XX1111"))
        XCTAssertNil(named("Rs.5 debited from A/c XX2222"))
        XCTAssertNil(named("POS PURCHASE XX2222"))
    }
}
