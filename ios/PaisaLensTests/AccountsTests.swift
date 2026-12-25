import XCTest
import SQLite3
@testable import PaisaLens

/// My accounts (docs/specs/my-accounts.md): detection, names, and the counting rules of §5.
@MainActor
final class AccountsTests: XCTestCase {
    let zone = TimeZone(identifier: "Asia/Kolkata")!
    let t0: Int64 = 1_766_570_400_000 // 24 Dec 2026, 15:30 IST
    let min: Int64 = 60_000
    let day: Int64 = 86_400_000
    var month: YearMonth { YearMonth.of(t0, zone) }
    var dir: URL!

    override func setUp() async throws {
        dir = FileManager.default.temporaryDirectory.appendingPathComponent("pl-acct-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    }

    override func tearDown() async throws { try? FileManager.default.removeItem(at: dir) }

    func memRepo() throws -> Repository { try Repository(store: nil, zone: zone) }
    func diskRepo() throws -> Repository { try Repository(store: try SQLiteStore(url: dir.appendingPathComponent("db.sqlite")), zone: zone) }

    func rec(_ amount: Int64, _ d: Direction, _ ts: Int64, acct: String?, who: String? = nil, kind: Kind = .PAYMENT,
             channel: Channel = .UPI, source: Source = .SMS, sender: String = "AD-HDFCBK", raw: String? = nil,
             balance: Int64? = nil, ref: String? = nil) -> ParsedRecord {
        let text = raw ?? "\(d == .DEBIT ? "Debited" : "Credited") Rs.\(amount / 100) A/c XX\(acct ?? "----") \(who ?? "") at \(ts)"
        return ParsedRecord(source: source, sender: sender, timestamp: ts, amountPaise: amount, direction: d, kind: kind, channel: channel,
                            ref: ref, accountLast4: acct, counterparty: who, balancePaise: balance,
                            rawHash: rawHashOf(source, sender, ts, text), raw: text, timeKnown: source != .STATEMENT)
    }

    func sms(_ sender: String, _ body: String, _ ts: Int64) -> ParsedRecord { SmsParser.parse(sender: sender, body: body, timestamp: ts).record! }

    func spent(_ repo: Repository) -> Int64 { Insights(zone: zone).summary(repo.views, month).netSpentPaise }
    func income(_ repo: Repository) -> Int64 { Insights(zone: zone).summary(repo.views, month).incomePaise }
    func txn(_ repo: Repository, _ amount: Int64, _ d: Direction) -> TxnEntity { repo.allTxns.first { $0.amountPaise == amount && $0.direction == d }! }

    func row(_ l4: String, type: AccountType? = nil, nickname: String? = nil, mine: Bool = true, linkedTo: String? = nil, manual: Bool = false, bank: String? = nil) -> AccountRow {
        AccountRow(key: AccountKeys.key(l4), last4: l4, bank: bank, type: type, nickname: nickname, mine: mine,
                   linkedTo: linkedTo.map(AccountKeys.key), manual: manual, createdAt: t0)
    }

    func cardStatement(_ l4: String, total: Int64, ts: Int64) -> CardEvent {
        CardEvent(cardLast4: l4, issuer: "ICICI", type: .STATEMENT, amountPaise: total, minDuePaise: total / 20,
                  dueDate: EpochDay.from(ms: ts, zone: zone) + 15, timestamp: ts, rawHash: "stmt\(l4)\(ts)")
    }

    // MARK: detection, names

    func testAutoDetectionAndTypeGuesses() throws {
        let repo = try memRepo()
        repo.ingest(sms("AD-HDFCBK", "Sent Rs.250.00 From HDFC Bank A/C *1234 To SWIGGY On 24/12/26 Ref 436512345678", t0))
        repo.ingest(sms("AD-HDFCBK", "Sent Rs.300.00 From HDFC Bank A/C *1234 To ZOMATO On 24/12/26 Ref 436512345690", t0 + min))
        repo.ingest(sms("VM-PLUXEE", "Rs. 240.00 spent from Pluxee Meal wallet, card ending 8899 at CAFE COFFEE DAY on 22-12-2026 13:05. Avl bal Rs. 1,960.00", t0 + 2 * min))
        repo.ingest(sms("AD-SBIINB", "Rs.500.00 debited from A/c XX7001 using SBI Debit Card at DMART on 24Dec26", t0 + 3 * min))
        repo.addCardEvent(cardStatement("4002", total: 10_000_00, ts: t0 - day))
        let b = repo.book
        XCTAssertEqual(b.account("1234")?.type, .SAVINGS)
        XCTAssertEqual(b.account("1234")?.bank, "HDFC")
        XCTAssertEqual(b.account("8899")?.type, .MEAL_CARD)
        XCTAssertEqual(b.account("8899")?.bank, "Pluxee")
        XCTAssertEqual(b.account("7001")?.type, .DEBIT_CARD)
        XCTAssertEqual(b.account("4002")?.type, .CREDIT_CARD)
        XCTAssertEqual(b.account("4002")?.key, "acct:4002")
        XCTAssertTrue(b.isMine("1234"), "auto-detected accounts are the user's by default")
        XCTAssertFalse(b.isMine(nil))
        XCTAssertTrue(repo.accountRows.isEmpty, "auto-detected accounts are not stored")

        // Same last4 at two banks: one row, the most frequent bank.
        repo.ingest(sms("AD-AXISBK", "INR 649.00 debited A/c no. XX1234 UPI/P2M/436512340099/NETFLIX Not you?", t0 + 4 * min))
        XCTAssertEqual(repo.book.accounts.values.filter { $0.last4 == "1234" }.count, 1)
        XCTAssertEqual(repo.book.account("1234")?.bank, "HDFC")
        XCTAssertTrue(repo.indexesConsistent())
    }

    func testNicknamesEverywhere() throws {
        let repo = try memRepo()
        repo.ingest(rec(100_00, .DEBIT, t0, acct: "1234", who: "SWIGGY", balance: 50_000_00))
        repo.addCardEvent(cardStatement("4002", total: 5_000_00, ts: t0))
        XCTAssertEqual(repo.saveAccount(row("1234", nickname: "Salary account")), 0, "a nickname changes no counting")
        repo.saveAccount(row("4002", nickname: "Travel card"))
        let a = try XCTUnwrap(repo.book.account("1234"))
        XCTAssertEqual(a.displayName, "Salary account")
        XCTAssertEqual(a.fullName, "Salary account (HDFC ••1234)")
        XCTAssertEqual(repo.views.first?.accountName, "Salary account")
        let bal = Balances.compute(records: repo.records.values.map(\.p), now: t0 + min, book: repo.book)
        XCTAssertEqual(bal.accounts.first?.displayName, "Salary account")
        XCTAssertEqual(bal.accounts.first?.filter.title, "Salary account (HDFC ••1234)")
        let card = Cards.summaries(events: repo.allCardEvents, txns: Array(repo.txns.values), now: t0 + min, zone: zone, book: repo.book)[0]
        XCTAssertEqual(card.title, "Travel card")
        XCTAssertEqual(card.fullTitle, "Travel card (ICICI ••4002)")
        let up = Upcoming.items(recurring: [], txns: [], cards: [card], now: t0 + min, zone: zone)
        XCTAssertEqual(up.first?.title, "Travel card bill")
        let plan = ReminderPlan.plan(cards: [card], upcoming: [], now: t0 + min, zone: zone)
        XCTAssertTrue(plan.first?.body.contains("Travel card (card ••4002)") ?? false, plan.first?.body ?? "")
        // Over 30 characters is cut.
        repo.saveAccount(row("1234", nickname: String(repeating: "x", count: 40)))
        XCTAssertEqual(repo.book.account("1234")?.nickname?.count, 30)
    }

    // MARK: §5.1 own-account transfers

    func testTransferBetweenOwnAccountsLinksAutomatically() throws {
        let repo = try memRepo()
        repo.ingest(rec(500_00, .DEBIT, t0 - day, acct: "9876", who: "DMART"))
        XCTAssertEqual(repo.ingest(rec(10_000_00, .DEBIT, t0, acct: "1234", who: "SHUBHAM SAVINGS")), .ADDED)
        XCTAssertEqual(repo.ingest(rec(10_000_00, .CREDIT, t0 + 2 * min, acct: "9876", who: "NEFT")), .LINKED)
        let d = txn(repo, 10_000_00, .DEBIT), c = txn(repo, 10_000_00, .CREDIT)
        XCTAssertEqual(d.transferPeerId, c.id)
        XCTAssertEqual(d.category, .TRANSFER)
        XCTAssertEqual(c.category, .TRANSFER)
        XCTAssertEqual(spent(repo), 500_00, "a transfer is neither spending")
        XCTAssertEqual(income(repo), 0, "nor income")
        XCTAssertTrue(repo.openReviews.isEmpty)
    }

    func testUnknownOrNotMineSideStillAsks() throws {
        // No accounts known (empty book): suggested, as before.
        let debit = rec(10_000_00, .DEBIT, t0, acct: "1234")
        let credit = rec(10_000_00, .CREDIT, t0 + min, acct: "9876")
        let cand = Matcher.Candidate(txnId: 1, amountPaise: debit.amountPaise, direction: .DEBIT, kind: .PAYMENT, timestamp: t0, records: [debit])
        guard case .ask(_, _, true) = Matcher.decide(credit, [cand], zone: zone) else { return XCTFail() }

        let repo = try memRepo()
        repo.ingest(rec(100_00, .DEBIT, t0 - day, acct: "9876"))
        repo.saveAccount(row("9876", mine: false))
        repo.ingest(debit)
        XCTAssertEqual(repo.ingest(credit), .ASKED)
        XCTAssertNil(txn(repo, 10_000_00, .DEBIT).transferPeerId)
    }

    func testStatementRowsSameOrNextDayLink() throws {
        let repo = try memRepo()
        let csvA = "Date,Narration,Withdrawal Amt.,Deposit Amt.\n24/12/2026,IMPS OUT 436500001111,25000.00,\n"
        let csvB = "Date,Narration,Withdrawal Amt.,Deposit Amt.\n25/12/2026,IMPS IN 436500002222,,25000.00\n"
        for r in StatementImporter.import(fileName: "hdfc.csv", content: csvA, accountLast4: "1234", zone: zone).records { repo.ingest(r) }
        for r in StatementImporter.import(fileName: "sbi.csv", content: csvB, accountLast4: "9876", zone: zone).records { repo.ingest(r) }
        let d = txn(repo, 25_000_00, .DEBIT)
        XCTAssertNotNil(d.transferPeerId)
        XCTAssertEqual(d.category, .TRANSFER)
        XCTAssertEqual(txn(repo, 25_000_00, .CREDIT).category, .TRANSFER)
    }

    func testAmbiguousPairIsNotLinked() throws {
        let repo = try memRepo()
        repo.ingest(rec(5_000_00, .DEBIT, t0, acct: "1234", who: "A"))
        repo.ingest(rec(5_000_00, .DEBIT, t0 + min, acct: "5555", who: "B"))
        repo.ingest(rec(5_000_00, .CREDIT, t0 + 2 * min, acct: "9876", who: "C"))
        XCTAssertTrue(repo.allTxns.allSatisfy { $0.transferPeerId == nil }, "two debits could be the credit's other side")
    }

    func testNarrationNamingOwnAccountIsTransfer() throws {
        let repo = try memRepo()
        repo.ingest(rec(100_00, .CREDIT, t0 - 10 * day, acct: "9876", who: "INTEREST"))
        repo.ingest(rec(7_000_00, .DEBIT, t0, acct: "1234", who: "FUNDS TRANSFER", raw: "Rs.7000 debited from A/c XX1234 TRANSFER TO XXXX9876 Ref 1"))
        XCTAssertEqual(txn(repo, 7_000_00, .DEBIT).category, .TRANSFER)
        // Bare digits never count; nor does a number that isn't one of your accounts.
        repo.ingest(rec(899_00, .DEBIT, t0, acct: "1234", who: "ECOM PUR 9876 ONLINE", raw: "ECOM PUR 9876 ONLINE"))
        XCTAssertNotEqual(txn(repo, 899_00, .DEBIT).category, .TRANSFER)
        repo.ingest(rec(650_00, .DEBIT, t0, acct: "1234", who: "SHOP", raw: "Rs.650 debited A/c XX1234 to XXXX4444"))
        XCTAssertNotEqual(txn(repo, 650_00, .DEBIT).category, .TRANSFER)
    }

    func testRejectedSuggestionIsNeverAutoLinked() throws {
        let repo = try memRepo()
        repo.ingest(rec(100_00, .DEBIT, t0 - day, acct: "9876"))
        repo.saveAccount(row("9876", mine: false))
        repo.ingest(rec(10_000_00, .DEBIT, t0, acct: "1234"))
        XCTAssertEqual(repo.ingest(rec(10_000_00, .CREDIT, t0 + min, acct: "9876")), .ASKED)
        repo.resolveReview(repo.openReviews[0].id, accept: false)
        repo.saveAccount(row("9876", mine: true))
        XCTAssertNil(txn(repo, 10_000_00, .DEBIT).transferPeerId, "the user said these aren't a transfer")
    }

    func testOpenSuggestionIsAnsweredWhenAccountBecomesMine() throws {
        let repo = try memRepo()
        repo.ingest(rec(100_00, .DEBIT, t0 - day, acct: "9876"))
        repo.saveAccount(row("9876", mine: false))
        repo.ingest(rec(10_000_00, .DEBIT, t0, acct: "1234"))
        XCTAssertEqual(repo.ingest(rec(10_000_00, .CREDIT, t0 + min, acct: "9876")), .ASKED)
        XCTAssertGreaterThan(repo.saveAccount(row("9876", mine: true)), 0)
        XCTAssertNotNil(txn(repo, 10_000_00, .DEBIT).transferPeerId)
        XCTAssertTrue(repo.openReviews.isEmpty)
    }

    // MARK: §2 self IDs

    func testSelfNameAndVpaAreTransfersAndUndoneWhenRemoved() throws {
        let repo = try memRepo()
        repo.ingest(rec(2_000_00, .DEBIT, t0, acct: "1234", who: "Shubham Yadav"))
        repo.ingest(rec(3_000_00, .CREDIT, t0 + min, acct: "1234", who: "shubham@okhdfc"))
        repo.ingest(rec(4_000_00, .DEBIT, t0 + 2 * min, acct: "1234", who: "SHUBHAM YADAV"))
        let locked = txn(repo, 4_000_00, .DEBIT).id
        repo.setCategory(locked, .RENT, applyToMerchant: false)
        XCTAssertEqual(txn(repo, 2_000_00, .DEBIT).category, .PEOPLE)
        XCTAssertEqual(spent(repo), 6_000_00)
        XCTAssertEqual(income(repo), 3_000_00)

        XCTAssertEqual(repo.addSelfId(SelfId.make(" shubham yadav ")!), 1)
        XCTAssertEqual(repo.selfIds.keys.sorted(), ["SHUBHAM YADAV"])
        XCTAssertEqual(repo.addSelfId(SelfId.make("Shubham@OKHDFC")!), 1)
        XCTAssertEqual(repo.selfIds["shubham@okhdfc"]?.kind, .VPA)
        XCTAssertEqual(txn(repo, 2_000_00, .DEBIT).category, .TRANSFER)
        XCTAssertEqual(txn(repo, 3_000_00, .CREDIT).category, .TRANSFER)
        XCTAssertEqual(txn(repo, 4_000_00, .DEBIT).category, .RENT, "locked categories are never touched")
        XCTAssertEqual(spent(repo), 4_000_00)
        XCTAssertEqual(income(repo), 0)

        repo.removeSelfId("SHUBHAM YADAV")
        repo.removeSelfId("shubham@okhdfc")
        XCTAssertEqual(txn(repo, 2_000_00, .DEBIT).category, .PEOPLE)
        XCTAssertEqual(txn(repo, 3_000_00, .CREDIT).category, .INCOME)
        XCTAssertEqual(spent(repo), 6_000_00)
    }

    func testCategorySurvivesMerge() throws {
        let repo = try memRepo()
        repo.addSelfId(SelfId.make("SHUBHAM YADAV")!)
        let day0 = StatementImporter.Day(year: 2026, month: 12, day: 24)
        repo.ingest(rec(2_000_00, .DEBIT, day0.timestamp(hour: 11, zone: zone), acct: "1234", who: "SHUBHAM YADAV"))
        let csv = "Date,Narration,Withdrawal Amt.,Deposit Amt.\n24/12/2026,UPI-SHUBHAM YADAV-436500003333,2000.00,\n"
        let r = StatementImporter.import(fileName: "s.csv", content: csv, accountLast4: "1234", zone: zone).records[0]
        XCTAssertEqual(repo.ingest(r), .MERGED)
        XCTAssertEqual(repo.txns.count, 1)
        XCTAssertEqual(repo.allTxns[0].category, .TRANSFER, "the merge's refresh keeps the account rule")
    }

    func testSelfIdSuggestionsFromTransfers() throws {
        let repo = try memRepo()
        repo.ingest(rec(10_000_00, .DEBIT, t0, acct: "1234", who: "SHUBHAM YADAV"))
        repo.ingest(rec(10_000_00, .CREDIT, t0 + min, acct: "9876", who: "Shubham Yadav"))
        repo.ingest(rec(5_000_00, .CREDIT, t0 + 2 * min, acct: "9876", who: "shubham.y@okicici"))
        repo.ingest(rec(5_000_00, .DEBIT, t0 + 3 * min, acct: "1234", who: "SHUBHAM Y"))
        let s = AccountRules.suggestSelfIds(txns: Array(repo.txns.values), records: { repo.records(of: $0).map(\.p) }, book: repo.book)
        XCTAssertTrue(s.contains { $0.value == "SHUBHAM YADAV" && $0.kind == .NAME }, "\(s)")
        XCTAssertTrue(s.contains { $0.value == "shubham.y@okicici" && $0.kind == .VPA }, "\(s)")
        XCTAssertTrue(repo.selfIds.isEmpty, "suggestions aren't saved")
    }

    // MARK: §5.2 credit card bill payments

    /// ₹10,000 card spend + ₹10,000 bill payment from the bank = ₹10,000 spent.
    func testCardBillPaymentNotDoubleCounted() throws {
        let repo = try memRepo()
        repo.addCardEvent(cardStatement("4002", total: 10_000_00, ts: t0 - 2 * day))
        repo.ingest(rec(10_000_00, .DEBIT, t0 - 3 * day, acct: "4002", who: "CROMA", channel: .CARD))
        // Paid through a bill-pay aggregator: counted as a bill today, before the rules.
        repo.ingest(rec(10_000_00, .DEBIT, t0, acct: "1234", who: "BILLDESK", channel: .NETBANKING))
        XCTAssertEqual(repo.allTxns.first { $0.accountLast4 == "1234" }?.category, .BILLS)
        XCTAssertEqual(spent(repo), 20_000_00, "without the card's message it looks like a ₹10,000 bill")
        // The card reports the payment the next day.
        repo.ingest(sms("AD-ICICIT", "We have received payment of Rs.10,000.00 towards your ICICI Bank Credit Card XX4002. Your available limit is Rs.1,47,660.00.", t0 + day - 4 * 3_600_000))
        let bill = repo.allTxns.first { $0.accountLast4 == "1234" }!
        XCTAssertEqual(bill.category, .CARD_BILL)
        XCTAssertFalse(bill.category.isSpending)
        XCTAssertEqual(spent(repo), 10_000_00)
        let payment = repo.allTxns.first { $0.accountLast4 == "4002" && $0.direction == .CREDIT }!
        XCTAssertEqual(payment.category, .CARD_BILL)
        XCTAssertEqual(income(repo), 0, "the card's payment received is not income")
        let card = Cards.summaries(events: repo.allCardEvents, txns: Array(repo.txns.values), now: t0 + day, zone: zone, book: repo.book)[0]
        XCTAssertEqual(card.status, .paid)
        XCTAssertEqual(card.paidPaise, 10_000_00, "counted once toward the statement")
    }

    func testCardBillByNarrationWithoutCardMessage() throws {
        let repo = try memRepo()
        repo.addCardEvent(cardStatement("4002", total: 10_000_00, ts: t0 - 2 * day))
        repo.ingest(rec(10_000_00, .DEBIT, t0 - 3 * day, acct: "4002", who: "CROMA", channel: .CARD))
        let csv = "Date,Narration,Withdrawal Amt.,Deposit Amt.\n24/12/2026,NEFT DR XXXXXXXXXXXX4002 ICICI,10000.00,\n"
        for r in StatementImporter.import(fileName: "hdfc.csv", content: csv, accountLast4: "1234", zone: zone).records { repo.ingest(r) }
        XCTAssertEqual(repo.allTxns.first { $0.accountLast4 == "1234" }?.category, .CARD_BILL)
        XCTAssertEqual(spent(repo), 10_000_00)
        let card = Cards.summaries(events: repo.allCardEvents, txns: Array(repo.txns.values), now: t0 + day, zone: zone, book: repo.book)[0]
        XCTAssertEqual(card.status, .paid, "the only card: a card-bill debit after the statement pays it")
    }

    func testCardPurchaseIsNeverABillPayment() throws {
        let repo = try memRepo()
        repo.addCardEvent(cardStatement("4002", total: 10_000_00, ts: t0 - 2 * day))
        repo.ingest(rec(10_000_00, .DEBIT, t0, acct: "4002", who: "CROMA", channel: .CARD))
        repo.ingest(sms("AD-ICICIT", "We have received payment of Rs.10,000.00 towards your ICICI Bank Credit Card XX4002.", t0 + 3_600_000))
        XCTAssertEqual(txn(repo, 10_000_00, .DEBIT).category, .SHOPPING)
        XCTAssertNil(txn(repo, 10_000_00, .DEBIT).transferPeerId)
        XCTAssertEqual(spent(repo), 10_000_00)
    }

    func testCardLearnedAfterItsPaymentsStillCounts() throws {
        let repo = try memRepo()
        repo.ingest(rec(10_000_00, .DEBIT, t0 - 3 * day, acct: "4002", who: "CROMA", channel: .CARD))
        repo.ingest(rec(10_000_00, .DEBIT, t0, acct: "1234", who: "BILLDESK", channel: .NETBANKING))
        repo.ingest(sms("AD-ICICIT", "We have received payment of Rs.10,000.00 towards your ICICI Bank Credit Card XX4002.", t0 + 3_600_000))
        XCTAssertNotEqual(repo.allTxns.first { $0.accountLast4 == "1234" }?.category, .CARD_BILL, "4002 isn't known as a card yet")
        repo.addCardEvent(cardStatement("4002", total: 10_000_00, ts: t0 - 2 * day))
        XCTAssertEqual(repo.allTxns.first { $0.accountLast4 == "1234" }?.category, .CARD_BILL, "re-evaluated once the card is known")
        XCTAssertEqual(spent(repo), 10_000_00)
    }

    func testPastedBatchWithStatementLinksBillPayment() throws {
        let model = AppModel.shared
        try model.repo.wipe()
        defer { try? model.repo.wipe() }
        _ = model.pasteMessages("""
            ICICI Bank Credit Card XX4002 statement: Total amount due Rs 10,000.00, minimum amount due Rs 500.00, due by 10-JAN-27.

            Sent Rs.10000.00 From HDFC Bank A/C *1234 To BILLDESK Ref 436599990011

            We have received payment of Rs.10,000.00 towards your ICICI Bank Credit Card XX4002.
            """)
        XCTAssertEqual(model.repo.allCardEvents.count, 1)
        let bill = try XCTUnwrap(model.repo.allTxns.first { $0.accountLast4 == "1234" })
        XCTAssertEqual(bill.category, .CARD_BILL)
        XCTAssertNotNil(bill.transferPeerId)
    }

    func testTransferToAccountSeenLaterIsReevaluated() throws {
        let repo = try memRepo()
        repo.ingest(rec(7_000_00, .DEBIT, t0, acct: "1234", who: "FUNDS TRANSFER", raw: "Rs.7000 debited from A/c XX1234 TRANSFER TO XXXX9876"))
        XCTAssertNotEqual(txn(repo, 7_000_00, .DEBIT).category, .TRANSFER, "9876 unknown")
        repo.ingest(rec(100_00, .CREDIT, t0 + 10 * day, acct: "9876", who: "INTEREST", sender: "AD-SBIINB"))
        XCTAssertEqual(txn(repo, 7_000_00, .DEBIT).category, .TRANSFER)
    }

    /// Through the real parsers: card bills named by payee, by "towards Credit Card", by
    /// statement narration; a debit-card purchase stays spending.
    func testCardBillWordingThroughParsers() throws {
        let repo = try memRepo()
        repo.addCardEvent(CardEvent(cardLast4: "5678", issuer: "SBI Card", type: .STATEMENT, amountPaise: 9_000_00, dueDate: EpochDay.from(ms: t0, zone: zone) + 10, timestamp: t0 - 5 * day, rawHash: "s1"))
        repo.addCardEvent(cardStatement("4002", total: 5_000_00, ts: t0 - 5 * day))
        repo.ingest(sms("AD-HDFCBK", "Sent Rs.300.00 From HDFC Bank A/C *1234 To SWIGGY On 24/12/26 Ref 436512340001", t0 - day))
        let payee = sms("AD-HDFCBK", "Sent Rs.9000.00 From HDFC Bank A/C *1234 To SBI CARD On 24/12/26 Ref 436512340002", t0)
        repo.ingest(payee)
        XCTAssertEqual(repo.allTxns.first { $0.amountPaise == 9_000_00 }?.category, .CARD_BILL, "\(payee)")
        let towards = sms("JD-KOTAKB", "Rs.5000.00 debited from A/c XX1234 towards Credit Card XX4002 payment on 24-12-26", t0 + min)
        repo.ingest(towards)
        let t = try XCTUnwrap(repo.allTxns.first { $0.amountPaise == 5_000_00 })
        XCTAssertEqual(t.category, .CARD_BILL, "parsed on \(t.accountLast4 ?? "-") channel \(t.channel)")
        let csv = "Date,Narration,Withdrawal Amt.,Deposit Amt.\n24/12/2026,CC PAYMENT ONLINE 436500007777,2500.00,\n"
        for r in StatementImporter.import(fileName: "hdfc.csv", content: csv, accountLast4: "1234", zone: zone).records { repo.ingest(r) }
        XCTAssertEqual(repo.allTxns.first { $0.amountPaise == 2_500_00 }?.category, .CARD_BILL)
        repo.ingest(sms("AD-SBIINB", "Rs.500.00 debited from A/c XX7001 using SBI Debit Card at DMART on 24Dec26", t0 + 2 * min))
        XCTAssertNotEqual(repo.allTxns.first { $0.amountPaise == 500_00 }?.category, .CARD_BILL)
        XCTAssertEqual(spent(repo), 300_00 + 500_00)
        let cards = Cards.summaries(events: repo.allCardEvents, txns: Array(repo.txns.values), now: t0 + day, zone: zone, book: repo.book)
        XCTAssertEqual(cards.first { $0.last4 == "4002" }?.cycleSpendPaise, 0, "the bank debit filed under the card isn't card spending")
        XCTAssertEqual(cards.first { $0.last4 == "4002" }?.status, .paid)
    }

    func testGuessedCardSharingLast4KeepsSalaryIncome() throws {
        let repo = try memRepo()
        repo.addCardEvent(cardStatement("4002", total: 5_000_00, ts: t0 - 5 * day))
        repo.ingest(rec(85_000_00, .CREDIT, t0, acct: "4002", who: "ACME PVT LTD", channel: .NETBANKING))
        XCTAssertEqual(txn(repo, 85_000_00, .CREDIT).category, .INCOME)
        repo.saveAccount(row("4002", type: .CREDIT_CARD))
        XCTAssertEqual(txn(repo, 85_000_00, .CREDIT).category, .CARD_BILL, "once the user says it's a card")
    }

    // MARK: §5.3 wallets and meal cards

    func testWalletTopUpAndMealCard() throws {
        let repo = try memRepo()
        repo.ingest(rec(50_00, .DEBIT, t0 - day, acct: "7777", who: "CHAI", sender: "AD-PAYTMB"))
        repo.saveAccount(row("7777", type: .WALLET, nickname: "Paytm wallet"))
        repo.ingest(rec(2_000_00, .DEBIT, t0, acct: "1234", who: "PAYTM ADD MONEY"))
        repo.ingest(rec(2_000_00, .CREDIT, t0 + min, acct: "7777", who: "HDFC BANK"))
        XCTAssertEqual(txn(repo, 2_000_00, .DEBIT).category, .WALLET)
        XCTAssertEqual(txn(repo, 2_000_00, .CREDIT).category, .TRANSFER)
        repo.ingest(rec(300_00, .DEBIT, t0 + 2 * min, acct: "7777", who: "SWIGGY"))
        XCTAssertEqual(spent(repo), 350_00, "wallet spends count; the top-up doesn't")
        XCTAssertEqual(income(repo), 0)

        // Meal card: employer load isn't income, spends are spending (Food by default).
        repo.ingest(sms("VM-PLUXEE", "Rs. 240.00 spent from Pluxee Meal wallet, card ending 8899 at CAFE COFFEE DAY on 22-12-2026 13:05. Avl bal Rs. 1,960.00", t0 + 3 * min))
        repo.ingest(rec(2_200_00, .CREDIT, t0 + 4 * min, acct: "8899", who: "ACME PVT LTD", sender: "VM-PLUXEE", raw: "Rs.2200 credited to your Pluxee meal card ending 8899"))
        repo.ingest(rec(180_00, .DEBIT, t0 + 5 * min, acct: "8899", who: "STALL 42", sender: "VM-PLUXEE", raw: "Rs.180 spent from Pluxee meal card ending 8899 at STALL 42"))
        XCTAssertEqual(repo.book.account("8899")?.type, .MEAL_CARD)
        XCTAssertEqual(txn(repo, 2_200_00, .CREDIT).category, .WALLET)
        XCTAssertEqual(txn(repo, 180_00, .DEBIT).category, .FOOD)
        XCTAssertEqual(income(repo), 0)
        XCTAssertEqual(spent(repo), 350_00 + 240_00 + 180_00)
    }

    // MARK: §5.4 loans

    func testLoanEmiIsSpendingAndLoanCreditIsNotIncome() throws {
        let repo = try memRepo()
        repo.ingest(rec(1_00, .CREDIT, t0 - 20 * day, acct: "5555", who: "HDFC LTD", sender: "AD-HDFCBK", balance: 4_00_000_00))
        repo.saveAccount(row("5555", type: .LOAN, nickname: "Home loan"))
        repo.ingest(rec(25_000_00, .DEBIT, t0, acct: "1234", who: "ACH DEBIT", raw: "Rs.25000 debited from A/c XX1234 for LOAN A/C XXXX5555 instalment"))
        let emi = txn(repo, 25_000_00, .DEBIT)
        XCTAssertEqual(emi.category, .EMI)
        XCTAssertTrue(emi.category.isSpending)
        repo.ingest(rec(25_000_00, .CREDIT, t0 + 3_600_000, acct: "5555", who: "EMI RECEIVED"))
        XCTAssertEqual(txn(repo, 25_000_00, .CREDIT).category, .EMI)
        XCTAssertEqual(spent(repo), 25_000_00, "EMI is spending, counted once")
        XCTAssertEqual(income(repo), 0)
        let bal = Balances.compute(records: repo.records.values.map(\.p), now: t0 + day, book: repo.book)
        XCTAssertTrue(bal.accounts.isEmpty, "a loan isn't money you have")
        XCTAssertEqual(bal.loans.first?.last4, "5555")
    }

    // MARK: §5.5 not mine

    func testNotMineExcludedEverywhereAndRestored() throws {
        let repo = try memRepo()
        let mom = "3321"
        repo.ingest(rec(85_000_00, .CREDIT, t0 - 20 * day, acct: "1234", who: "ACME PVT LTD", balance: 1_00_000_00))
        for m in 0..<4 {
            repo.ingest(rec(649_00, .DEBIT, t0 - Int64(m) * 30 * day, acct: "1234", who: "NETFLIX"))
            repo.ingest(rec(1_499_00, .DEBIT, t0 - Int64(m) * 30 * day + 3_600_000, acct: mom, who: "AIRTEL", sender: "JD-KOTAKB", balance: 20_000_00))
        }
        repo.ingest(rec(5_000_00, .CREDIT, t0 - day, acct: mom, who: "PENSION", sender: "JD-KOTAKB"))
        let before = repo.allTxns
        let ins = Insights(zone: zone)
        let s0 = ins.summary(repo.views, month)
        XCTAssertEqual(s0.spentPaise, 649_00 + 1_499_00)
        XCTAssertEqual(ins.recurring(repo.views).count, 2)

        XCTAssertEqual(repo.saveAccount(row(mom, mine: false)), 5, "the 5 transactions on that account")
        XCTAssertEqual(repo.allTxns, before, "nothing stored changes: not mine is not an exclusion")
        XCTAssertFalse(repo.allTxns.contains { $0.excluded })
        let s1 = ins.summary(repo.views, month)
        XCTAssertEqual(s1.spentPaise, 649_00)
        XCTAssertEqual(s1.incomePaise, 85_000_00, "their pension isn't your income")
        XCTAssertEqual(s1.spentFilter.total(s1.spentFilter.apply(repo.views, zone: zone)).paise, s1.netSpentPaise)
        XCTAssertEqual(ins.recurring(repo.views).map(\.merchant), ["Netflix"], "patterns / upcoming leave it out")
        let o = Patterns(zone: zone).overview(repo.views, end: month, months: 6)
        XCTAssertEqual(o.totalSpentPaise, 4 * 649_00)
        let bal = Balances.compute(records: repo.records.values.map(\.p), now: t0, book: repo.book)
        XCTAssertEqual(bal.accounts.map(\.last4), ["1234"], "left out of balances and net worth")
        XCTAssertEqual(bal.netWorthPaise, 1_00_000_00)
        // Still listed under the account, marked and not counted.
        let f = TxnFilter(accountLast4: mom, title: "Mom")
        let list = f.apply(repo.views, zone: zone)
        XCTAssertEqual(list.count, 5)
        XCTAssertTrue(list.allSatisfy(\.notMine))
        XCTAssertEqual(f.total(list).count, 0)
        XCTAssertEqual(repo.book.account(mom)?.group, .notMine)

        XCTAssertEqual(repo.saveAccount(row(mom, mine: true)), 5)
        XCTAssertEqual(repo.allTxns, before)
        XCTAssertEqual(ins.summary(repo.views, month).spentPaise, s0.spentPaise)
        XCTAssertEqual(ins.summary(repo.views, month).incomePaise, s0.incomePaise)
    }

    func testNotMineCardLeavesCardsUpcomingAndReminders() throws {
        let repo = try memRepo()
        repo.addCardEvent(cardStatement("4002", total: 5_000_00, ts: t0))
        XCTAssertEqual(Cards.summaries(events: repo.allCardEvents, txns: [], now: t0 + min, zone: zone, book: repo.book).count, 1)
        repo.saveAccount(row("4002", mine: false))
        let cards = Cards.summaries(events: repo.allCardEvents, txns: [], now: t0 + min, zone: zone, book: repo.book)
        XCTAssertTrue(cards.isEmpty)
        XCTAssertEqual(Cards.duesPaise(cards), 0)
        XCTAssertTrue(ReminderPlan.plan(cards: cards, upcoming: [], now: t0 + min, zone: zone).isEmpty)
    }

    func testTransferToFamilyAccountIsSpending() throws {
        let repo = try memRepo()
        repo.ingest(rec(10_000_00, .DEBIT, t0, acct: "1234", who: "MOM", ref: "436512349999"))
        repo.ingest(rec(10_000_00, .CREDIT, t0 + min, acct: "3321", who: "SHUBHAM", sender: "JD-KOTAKB", ref: "436512349999"))
        XCTAssertNotNil(txn(repo, 10_000_00, .DEBIT).transferPeerId, "same reference: linked")
        XCTAssertEqual(spent(repo), 0)
        repo.saveAccount(row("3321", mine: false))
        XCTAssertNotEqual(txn(repo, 10_000_00, .DEBIT).category, .TRANSFER, "money sent to someone else's account")
        XCTAssertEqual(spent(repo), 10_000_00)
        XCTAssertEqual(income(repo), 0, "their side isn't counted")
        repo.saveAccount(row("3321", mine: true))
        XCTAssertEqual(spent(repo), 0)
    }

    // MARK: §5.6 linked debit card

    func testLinkedDebitCardMergesAndRollsUp() throws {
        let repo = try memRepo()
        let day0 = StatementImporter.Day(year: 2026, month: 12, day: 24)
        repo.ingest(rec(100_00, .DEBIT, t0 - 5 * day, acct: "1234", who: "SWIGGY", balance: 40_000_00))
        repo.ingest(rec(899_00, .DEBIT, day0.timestamp(hour: 16, zone: zone), acct: "5678", who: "MYNTRA", channel: .CARD,
                        raw: "Spent Rs.899 On HDFC Bank Debit Card 5678 At MYNTRA. Avl bal Rs.39,101", balance: 39_101_00))
        XCTAssertEqual(repo.book.account("5678")?.type, .DEBIT_CARD)
        repo.saveAccount(row("5678", type: .DEBIT_CARD, linkedTo: "1234"))
        XCTAssertTrue(repo.book.same("5678", "1234"))
        let csv = "Date,Narration,Withdrawal Amt.,Deposit Amt.\n24/12/2026,POS 416021XXXXXX5678 MYNTRA,899.00,\n"
        let row1 = StatementImporter.import(fileName: "hdfc.csv", content: csv, accountLast4: "1234", zone: zone).records[0]
        XCTAssertEqual(repo.ingest(row1), .MERGED, "the card SMS and the account's statement row are one purchase")
        XCTAssertEqual(repo.txns.count, 2)
        XCTAssertNotEqual(repo.allTxns.first { $0.amountPaise == 899_00 }?.category, .TRANSFER)
        // Balances: the card's balance message is the account's, counted once.
        let bal = Balances.compute(records: repo.records.values.map(\.p), now: t0, book: repo.book)
        XCTAssertEqual(bal.accounts.map(\.last4), ["1234"])
        XCTAssertEqual(bal.accounts[0].balancePaise, 39_101_00)
        XCTAssertEqual(bal.netWorthPaise, 39_101_00)
        // The account's drill-down includes the card.
        let f = bal.accounts[0].filter
        XCTAssertEqual(f.accounts, ["1234", "5678"])
        XCTAssertEqual(f.apply(repo.views, zone: zone).count, 2)
        // "How you paid" groups the card under the account's name.
        let s = Insights(zone: zone).summary(repo.views, month)
        XCTAssertEqual(s.byAccount.map(\.0), ["HDFC ••1234"])
        XCTAssertEqual(s.accountFilter("HDFC ••1234").total(s.accountFilter("HDFC ••1234").apply(repo.views, zone: zone)).paise, s.byAccount[0].1)
    }

    func testLinkGuards() {
        let b = AccountBook(stats: ["1234": AccountStats(records: 1), "5678": AccountStats(records: 1)], cards: [:],
                            rows: [row("1234", linkedTo: "5678"), row("5678", linkedTo: "1234"), row("9999", linkedTo: "9999")], selfIds: [])
        XCTAssertNotNil(b.root("1234"), "a cycle doesn't hang")
        XCTAssertNil(b.account("9999")?.linkedTo, "no self link")
    }

    // MARK: §5.7 summaries by account type

    func testBalancesOnlyBankWalletMeal() throws {
        let repo = try memRepo()
        repo.ingest(rec(100_00, .DEBIT, t0, acct: "1234", balance: 50_000_00))
        repo.ingest(rec(100_00, .DEBIT, t0, acct: "4002", who: "X", channel: .UPI, sender: "AD-ICICIB", raw: "Rs.100 debited A/c XX4002 Avl Lmt Rs.90,000", balance: 90_000_00))
        repo.ingest(rec(100_00, .DEBIT, t0, acct: "7777", sender: "AD-PAYTMB", raw: "Rs.100 paid from wallet 7777 bal 900", balance: 900_00))
        var bal = Balances.compute(records: repo.records.values.map(\.p), now: t0 + min, book: repo.book)
        XCTAssertEqual(Set(bal.accounts.map(\.last4)), ["1234", "4002", "7777"], "a guessed type never hides a balance")
        repo.saveAccount(row("4002", type: .CREDIT_CARD))
        repo.saveAccount(row("7777", type: .WALLET))
        bal = Balances.compute(records: repo.records.values.map(\.p), now: t0 + min, book: repo.book)
        XCTAssertEqual(bal.accounts.map(\.last4), ["1234"])
        XCTAssertEqual(bal.mealCards.map(\.last4), ["7777"])
        XCTAssertEqual(bal.netWorthPaise, 50_000_00)
    }

    // MARK: §5.8 recompute

    func testConfigureThenIngestEqualsIngestThenConfigure() throws {
        func feed(_ r: Repository) {
            r.addCardEvent(cardStatement("4002", total: 10_000_00, ts: t0 - 2 * day))
            r.ingest(rec(10_000_00, .DEBIT, t0 - 3 * day, acct: "4002", who: "CROMA", channel: .CARD))
            r.ingest(rec(10_000_00, .DEBIT, t0, acct: "1234", who: "BILLDESK"))
            r.ingest(rec(10_000_00, .CREDIT, t0 + day, acct: "4002", who: "PAYMENT RECEIVED", kind: .BILL_PAYMENT))
            r.ingest(rec(2_000_00, .DEBIT, t0, acct: "1234", who: "Shubham Yadav"))
            r.ingest(rec(25_000_00, .DEBIT, t0, acct: "1234", who: "ACH", raw: "debited A/c XX1234 LOAN A/C XXXX5555"))
            r.ingest(rec(1_499_00, .DEBIT, t0, acct: "3321", who: "AIRTEL", sender: "JD-KOTAKB"))
            r.ingest(rec(10_00, .CREDIT, t0 - 9 * day, acct: "5555", who: "LOAN"))
        }
        func configure(_ r: Repository) {
            r.saveAccount(row("5555", type: .LOAN))
            r.saveAccount(row("3321", mine: false))
            r.addSelfId(SelfId.make("SHUBHAM YADAV")!)
        }
        let a = try memRepo(); configure(a); feed(a)
        let b = try memRepo(); feed(b); configure(b)
        func shape(_ r: Repository) -> [String] {
            r.allTxns.map { "\($0.amountPaise)|\($0.direction)|\($0.category)|\($0.transferPeerId != nil)" }.sorted()
        }
        XCTAssertEqual(shape(a), shape(b))
        XCTAssertEqual(spent(a), spent(b))
        XCTAssertEqual(spent(a), 10_000_00 + 25_000_00)
    }

    func testRecomputeIsFastAndKeepsIndexes() throws {
        let repo = try memRepo()
        let names = ["SWIGGY", "ZOMATO", "AMAZON", "SHUBHAM YADAV", "UBER", "NETFLIX", "JIO", "DMART"]
        var recs: [ParsedRecord] = []
        for i in 0..<3000 {
            let ts = t0 - Int64(i) * day * 365 / 3000
            let acct = ["1234", "9876", "3321", "5678"][i % 4]
            recs.append(rec(Int64(100 + (i * 37) % 4000) * 100, i % 9 == 0 ? .CREDIT : .DEBIT, ts, acct: acct, who: names[i % names.count],
                            raw: "Rs.\(i) A/c XX\(acct) \(names[i % names.count]) \(i % 5 == 0 ? "TO XXXX9876" : "")"))
        }
        let s0 = Date()
        repo.ingestAll(recs)
        let ingestMs = Date().timeIntervalSince(s0) * 1000
        XCTAssertLessThan(ingestMs, 1200, "3,000 rows with the rules took \(Int(ingestMs)) ms")
        let start = Date()
        let n = repo.saveAccount(row("3321", mine: false)) + repo.saveAccount(row("5678", type: .DEBIT_CARD, linkedTo: "1234")) +
            repo.addSelfId(SelfId.make("SHUBHAM YADAV")!) + repo.saveAccount(row("9876", type: .LOAN))
        let ms = Date().timeIntervalSince(start) * 1000 / 4
        print("PLTIMING ingest3000=\(Int(ingestMs))ms recomputeAvg=\(Int(ms))ms changed=\(n)")
        XCTAssertGreaterThan(n, 0)
        XCTAssertLessThan(ms, 600, "a recompute over 3,000 transactions took \(Int(ms)) ms")
        XCTAssertTrue(repo.indexesConsistent())
        XCTAssertEqual(repo.txns.count, 3000)
    }

    func testRecomputeIsOneWriteAndPersists() throws {
        let repo = try diskRepo()
        repo.ingest(rec(2_000_00, .DEBIT, t0, acct: "1234", who: "Shubham Yadav"))
        repo.ingest(rec(500_00, .DEBIT, t0, acct: "3321", who: "AIRTEL"))
        let v = repo.version
        XCTAssertEqual(repo.addSelfId(SelfId.make("Shubham Yadav")!), 1)
        XCTAssertEqual(repo.version, v + 1, "one write")
        repo.saveAccount(row("3321", type: .SAVINGS, nickname: "Mom", mine: false))
        repo.detachStore()
        let again = try diskRepo()
        XCTAssertEqual(again.selfIds.keys.sorted(), ["SHUBHAM YADAV"])
        XCTAssertEqual(again.accountRows["acct:3321"]?.mine, false)
        XCTAssertEqual(again.accountRows["acct:3321"]?.nickname, "Mom")
        XCTAssertEqual(again.allTxns.first { $0.amountPaise == 2_000_00 }?.category, .TRANSFER)
        XCTAssertTrue(again.views.first { $0.accountLast4 == "3321" }!.notMine)
    }

    func testManualAccountsAndDelete() throws {
        let repo = try memRepo()
        repo.saveAccount(row("001234", type: .SAVINGS, nickname: "Joint", manual: true, bank: "SBI"))
        XCTAssertTrue(repo.canDeleteAccount("acct:001234"))
        XCTAssertEqual(AccountRules.statementChoices(repo.book).map(\.key), ["acct:001234"])
        XCTAssertEqual(repo.book.account("1234")?.key, "acct:001234", "SMS keep 4 digits; a 6-digit manual account matches")
        repo.ingest(rec(100_00, .DEBIT, t0, acct: "1234", who: "X"))
        XCTAssertEqual(repo.book.account("1234")?.key, "acct:1234", "an exact detected last4 wins")
        let manual2 = row("4545", type: .CURRENT, manual: true)
        repo.saveAccount(manual2)
        repo.ingest(rec(100_00, .DEBIT, t0, acct: "4545", who: "Y"))
        XCTAssertFalse(repo.deleteAccount("acct:4545"), "has transactions")
        XCTAssertFalse(repo.deleteAccount("acct:1234"), "only manual accounts")
        XCTAssertTrue(repo.deleteAccount("acct:001234"))
        XCTAssertNil(repo.accountRows["acct:001234"])
    }

    // MARK: §3 statement import

    func testStatementAccountPreselection() throws {
        let repo = try memRepo()
        repo.ingest(rec(100_00, .DEBIT, t0, acct: "1234", who: "X"))
        repo.ingest(rec(100_00, .DEBIT, t0, acct: "9876", who: "Y", sender: "AD-SBIINB"))
        repo.addCardEvent(cardStatement("4002", total: 1_00, ts: t0))
        let choices = AccountRules.statementChoices(repo.book)
        XCTAssertEqual(Set(choices.map(\.last4)), ["1234", "9876"], "credit cards aren't offered")
        XCTAssertEqual(AccountRules.preselect("Statement of Account  A/c XXXX1234\nDate Narration", choices: choices)?.last4, "1234")
        XCTAssertEqual(AccountRules.preselect("Account No : 00000032109876  IFSC SBIN0001", choices: choices)?.last4, "9876")
        XCTAssertEqual(AccountRules.preselect("A/c No: …1234", choices: choices)?.last4, "1234")
        XCTAssertEqual(AccountRules.preselect("Account Number: XXXXXXXX9876", choices: choices)?.last4, "9876")
        XCTAssertNil(AccountRules.preselect("Statement for 01/12/2026 to 31/12/2026", choices: choices))
        XCTAssertNil(AccountRules.preselect("A/c XXXX5555", choices: choices), "not one of the choices")
        XCTAssertNil(AccountRules.preselect("Date,Narration,Withdrawal Amt.,Deposit Amt.\n24/12/2026,TRANSFER TO XXXX9876,500.00,\n", choices: choices),
                     "a transaction row isn't the statement's account")
        repo.saveAccount(row("9876", mine: false))
        XCTAssertEqual(AccountRules.statementChoices(repo.book).map(\.last4), ["1234"], "only your accounts")
    }

    func testStatementReimportWithAccountDoesNotDuplicate() throws {
        let model = AppModel.shared
        try model.repo.wipe()
        defer { try? model.repo.wipe() }
        let url = dir.appendingPathComponent("hdfc.csv")
        try "Date,Narration,Withdrawal Amt.,Deposit Amt.\n24/12/2026,UPI-SWIGGY-436500004444,250.00,\n23/12/2026,UPI-ZOMATO-436500005555,300.00,\n"
            .write(to: url, atomically: true, encoding: .utf8)
        _ = model.importFile(url, accountLast4: nil)
        XCTAssertEqual(model.repo.txns.count, 2)
        // With an account, the result carries the statement's reconciliation id (kept even when every row was there).
        guard case .statement(let m, _) = model.importFile(url, accountLast4: "1234") else { return XCTFail() }
        XCTAssertEqual(model.repo.txns.count, 2, m)
        XCTAssertTrue(m.contains("2 already there"), m)
        XCTAssertEqual(model.statementAccountGuess(url), nil)
    }

    // MARK: backup, wipe, migration

    func testBackupRoundTripWithAccountKeys() throws {
        let repo = try memRepo()
        repo.ingest(rec(100_00, .DEBIT, t0, acct: "3321", who: "X"))
        repo.saveAccount(row("3321", type: .SAVINGS, nickname: "Mom's account", mine: false))
        repo.saveAccount(row("5678", type: .DEBIT_CARD, linkedTo: "1234", manual: true, bank: "HDFC"))
        repo.addSelfId(SelfId.make("shubham@okhdfc")!)
        let json = try Backup.json(repo.snapshot)
        let root = try XCTUnwrap(try JSONSerialization.jsonObject(with: json) as? [String: Any])
        let accts = try XCTUnwrap(root["accounts"] as? [[String: Any]])
        XCTAssertEqual(Set(accts[0].keys), ["k", "l4", "b", "ty", "n", "m", "ln", "man", "t"])
        let mom = try XCTUnwrap(accts.first { $0["k"] as? String == "acct:3321" })
        XCTAssertEqual(mom["m"] as? Int, 0)
        XCTAssertEqual(mom["n"] as? String, "Mom's account")
        XCTAssertTrue(mom["ln"] is NSNull)
        let card = try XCTUnwrap(accts.first { $0["k"] as? String == "acct:5678" })
        XCTAssertEqual(card["ln"] as? String, "acct:1234")
        XCTAssertEqual(card["man"] as? Int, 1)
        XCTAssertEqual(card["ty"] as? String, "DEBIT_CARD")
        let ids = try XCTUnwrap(root["selfIds"] as? [[String: Any]])
        XCTAssertEqual(ids.first?["v"] as? String, "shubham@okhdfc")
        XCTAssertEqual(ids.first?["kind"] as? String, "VPA")
        XCTAssertNotNil(ids.first?["t"])

        let other = try diskRepo()
        try other.replaceAll(with: try Backup.snapshot(fromJSON: json))
        XCTAssertEqual(other.accountRows, repo.accountRows)
        XCTAssertEqual(other.selfIds, repo.selfIds)
        XCTAssertTrue(other.views[0].notMine)
        other.detachStore()
        let reopened = try diskRepo()
        XCTAssertEqual(reopened.accountRows, repo.accountRows)
        XCTAssertEqual(reopened.selfIds, repo.selfIds)

        // An older / Android backup without the keys restores with none.
        var old = root; old["accounts"] = nil; old["selfIds"] = nil
        let snap = try Backup.snapshot(fromJSON: try JSONSerialization.data(withJSONObject: old))
        XCTAssertTrue(snap.accounts.isEmpty && snap.selfIds.isEmpty)
        // Booleans written as true/false read too.
        var bools = root
        bools["accounts"] = [["k": "acct:1111", "l4": "1111", "m": false, "man": true, "t": 1]]
        let b = try Backup.snapshot(fromJSON: try JSONSerialization.data(withJSONObject: bools))
        XCTAssertEqual(b.accounts.first?.mine, false)
        XCTAssertEqual(b.accounts.first?.manual, true)

        try reopened.wipe()
        XCTAssertTrue(reopened.accountRows.isEmpty && reopened.selfIds.isEmpty)
        reopened.detachStore()
        let wiped = try diskRepo()
        XCTAssertTrue(wiped.accountRows.isEmpty && wiped.selfIds.isEmpty, "wipe clears both tables")
    }

    /// A version-2 database (dismissals, deleted_hashes; no accounts / self_ids) migrates to 3 in
    /// place and keeps its rows; the account rules run once over the old data.
    func testMigratesVersion2DatabaseInPlace() throws {
        let url = dir.appendingPathComponent("db.sqlite")
        let r2 = try Repository(store: try SQLiteStore(url: url), zone: zone)
        r2.addCardEvent(cardStatement("4002", total: 10_000_00, ts: t0 - 2 * day))
        r2.ingest(rec(10_000_00, .DEBIT, t0 - 3 * day, acct: "4002", who: "CROMA", channel: .CARD))
        r2.ingest(rec(10_000_00, .DEBIT, t0, acct: "1234", who: "BILLDESK"))
        r2.ingest(rec(10_000_00, .CREDIT, t0 + day, acct: "4002", who: "PAYMENT", kind: .BILL_PAYMENT))
        r2.dismiss("acct:9999", kind: .HIDE_ACCOUNT)
        r2.detachStore()
        var db: OpaquePointer?
        XCTAssertEqual(sqlite3_open(url.path, &db), SQLITE_OK)
        XCTAssertEqual(sqlite3_exec(db, "DROP TABLE accounts", nil, nil, nil), SQLITE_OK)
        XCTAssertEqual(sqlite3_exec(db, "DROP TABLE self_ids", nil, nil, nil), SQLITE_OK)
        // As stored by the old app: no links, the categorizer's category.
        XCTAssertEqual(sqlite3_exec(db, "UPDATE txn SET json = CAST(json_remove(json_set(CAST(json AS TEXT), '$.category', 'BILLS'), '$.transferPeerId') AS BLOB) WHERE CAST(json AS TEXT) LIKE '%transferPeerId%'", nil, nil, nil), SQLITE_OK)
        XCTAssertEqual(sqlite3_exec(db, "DELETE FROM kv WHERE k = '\(Repository.RULES_KEY)'", nil, nil, nil), SQLITE_OK)
        XCTAssertEqual(sqlite3_exec(db, "PRAGMA user_version = 2", nil, nil, nil), SQLITE_OK)
        sqlite3_close(db)

        let store = try SQLiteStore(url: url)
        XCTAssertEqual(try store.userVersion(), SQLiteStore.schemaVersion)
        let repo = try Repository(store: store, zone: zone)
        XCTAssertEqual(repo.txns.count, 3)
        XCTAssertEqual(repo.allCardEvents.count, 1)
        XCTAssertEqual(repo.dismissals["acct:9999"]?.kind, .HIDE_ACCOUNT)
        XCTAssertTrue(repo.accountRows.isEmpty && repo.selfIds.isEmpty)
        XCTAssertEqual(repo.allTxns.first { $0.accountLast4 == "1234" }?.category, .CARD_BILL, "rules applied once to old data")
        XCTAssertNotNil(repo.allTxns.first { $0.accountLast4 == "1234" }?.transferPeerId)
        XCTAssertEqual(spent(repo), 10_000_00)
        repo.saveAccount(row("1234", nickname: "Salary"))
        repo.addSelfId(SelfId.make("ME")!)
        repo.detachStore()
        let again = try Repository(store: try SQLiteStore(url: url), zone: zone)
        XCTAssertEqual(again.accountRows["acct:1234"]?.nickname, "Salary")
        XCTAssertEqual(again.selfIds["ME"]?.kind, .NAME)
        XCTAssertEqual(again.txns.count, 3)
    }
}
