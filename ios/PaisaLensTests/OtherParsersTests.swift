import XCTest
@testable import PaisaLens

/// Port of OtherParsersTest.kt plus iOS-specific port traps (CRLF, 2-digit years, PDF text).
final class OtherParsersTests: XCTestCase {
    let zone = TimeZone(identifier: "Asia/Kolkata")!

    func testNotificationFormats() {
        let p = NotificationParser.parse(packageName: "com.phonepe.app", title: "Payment Successful", text: "Paid ₹250 to Swiggy", timestamp: 1, notificationKey: "k1")!
        XCTAssertEqual(p.amountPaise, 25000); XCTAssertEqual(p.direction, .DEBIT); XCTAssertEqual(p.counterparty, "Swiggy")
        let g = NotificationParser.parse(packageName: "com.google.android.apps.nbu.paisa.user", title: "Rahul Kumar", text: "Rahul Kumar sent you ₹1,000", timestamp: 1, notificationKey: "k2")!
        XCTAssertEqual(g.amountPaise, 100000); XCTAssertEqual(g.direction, .CREDIT); XCTAssertEqual(g.counterparty, "Rahul Kumar")
        let r = NotificationParser.parse(packageName: "net.one97.paytm", title: nil, text: "₹500 received from Priya Sharma in your bank account", timestamp: 1, notificationKey: "k3")!
        XCTAssertEqual(r.direction, .CREDIT); XCTAssertEqual(r.counterparty, "Priya Sharma")
    }

    func testNotificationIgnoresOtherAppsAndNoise() {
        XCTAssertNil(NotificationParser.parse(packageName: "com.whatsapp", title: "Rahul", text: "Paid ₹250 to Swiggy", timestamp: 1))
        XCTAssertNil(NotificationParser.parse(packageName: "com.phonepe.app", title: "Offer", text: "Get cashback up to ₹100 on your next recharge", timestamp: 1))
        XCTAssertNil(NotificationParser.parse(packageName: "com.phonepe.app", title: "Request", text: "Rahul requested ₹200 from you", timestamp: 1))
        XCTAssertNil(NotificationParser.parse(packageName: "com.phonepe.app", title: "Payment failed", text: "Payment of ₹300 to Zomato failed", timestamp: 1))
    }

    func testNotificationRepostIsSameHash() {
        let a = NotificationParser.parse(packageName: "com.phonepe.app", title: "Payment Successful", text: "Paid ₹250 to Swiggy", timestamp: 1, notificationKey: "key")!
        let b = NotificationParser.parse(packageName: "com.phonepe.app", title: "Payment Successful", text: "Paid ₹250 to Swiggy", timestamp: 99_999, notificationKey: "key")!
        let c = NotificationParser.parse(packageName: "com.phonepe.app", title: "Payment Successful", text: "Paid ₹250 to Swiggy", timestamp: 99_999, notificationKey: "other-key")!
        XCTAssertEqual(a.rawHash, b.rawHash); XCTAssertNotEqual(a.rawHash, c.rawHash)
    }

    static let hdfcCsv = """
        HDFC BANK Ltd. Statement of accounts
        Account No : XXXXXXXX1234
        Date,Narration,Chq./Ref.No.,Value Dt,Withdrawal Amt.,Deposit Amt.,Closing Balance
        24/12/26,UPI-SWIGGY-swiggy@icici-ICIC0000001-436512345678-Payment,0000436512345678,24/12/26,450.00,,"10,550.00"
        25/12/26,NEFT CR-ACME PVT LTD-SALARY,N123456789012,25/12/26,,"85,000.00","95,550.00"
        ,,,,,,
        """

    func testBankCsvWithDebitCreditColumns() {
        let rep = StatementImporter.import(fileName: "hdfc.csv", content: Self.hdfcCsv, accountLast4: "1234", zone: zone)
        XCTAssertTrue(rep.headerFound)
        XCTAssertEqual(rep.records.count, 2)
        let a = rep.records[0]
        XCTAssertEqual(a.amountPaise, 45000); XCTAssertEqual(a.direction, .DEBIT)
        XCTAssertEqual(a.counterparty, "SWIGGY"); XCTAssertEqual(a.channel, .UPI)
        XCTAssertEqual(Matcher.normRef(a.ref!), "436512345678")
        XCTAssertEqual(rep.records[1].direction, .CREDIT)
        XCTAssertEqual(rep.records[1].amountPaise, 8500000)
        // Port trap: "24/12/26" must be 24 Dec 2026 at noon IST, not the year 26 AD.
        XCTAssertEqual(a.timestamp, StatementImporter.Day(year: 2026, month: 12, day: 24).timestamp(hour: 12, zone: zone))
        XCTAssertEqual(YearMonth.of(a.timestamp, zone), YearMonth(2026, 12))
        XCTAssertFalse(a.timeKnown)
    }

    func testCrlfCsvSplitsRows() {
        let crlf = Self.hdfcCsv.replacingOccurrences(of: "\n", with: "\r\n")
        let rep = StatementImporter.import(fileName: "hdfc.csv", content: crlf, accountLast4: "1234", zone: zone)
        XCTAssertTrue(rep.headerFound)
        XCTAssertEqual(rep.records.count, 2)
        XCTAssertEqual(rep.records[1].amountPaise, 8500000)
    }

    func testAppCsvWithAmountAndType() {
        let csv = "Date,Transaction Details,Type,Amount,UTR No\n\"Dec 24, 2026 10:15 pm\",Paid to Zomato,Debit,\"₹ 320\",436512345111\nDec 25 2026,Bad row,,,\n"
        let rep = StatementImporter.import(fileName: "phonepe.csv", content: csv, accountLast4: nil, zone: zone)
        XCTAssertEqual(rep.records.count, 1)
        XCTAssertEqual(rep.records[0].counterparty, "Zomato")
        XCTAssertEqual(rep.records[0].amountPaise, 32000)
        XCTAssertEqual(rep.skippedRows, 1)
    }

    func testReimportSameRowsSameHash() {
        let csv = "Date,Narration,Withdrawal,Deposit\n24/12/2026,UPI-ZEPTO-436512345000,99.00,\n"
        let a = StatementImporter.import(fileName: "a.csv", content: csv, accountLast4: "1234", zone: zone).records[0]
        let b = StatementImporter.import(fileName: "renamed.csv", content: csv, accountLast4: "1234", zone: zone).records[0]
        XCTAssertEqual(a.rawHash, b.rawHash)
    }

    func testUnknownCsvReportsNoHeader() {
        XCTAssertFalse(StatementImporter.import(fileName: "x.csv", content: "foo,bar\n1,2\n").headerFound)
    }

    func testDateFormats() {
        let cases: [(String, StatementImporter.Day)] = [
            ("24/12/2026", .init(year: 2026, month: 12, day: 24)), ("24/12/26", .init(year: 2026, month: 12, day: 24)),
            ("24-12-26", .init(year: 2026, month: 12, day: 24)), ("2026-12-24", .init(year: 2026, month: 12, day: 24)),
            ("24.12.2026", .init(year: 2026, month: 12, day: 24)), ("24 Dec 2026", .init(year: 2026, month: 12, day: 24)),
            ("24-DEC-26", .init(year: 2026, month: 12, day: 24)), ("Dec 4, 2026", .init(year: 2026, month: 12, day: 4)),
            ("4 Dec 2026", .init(year: 2026, month: 12, day: 4)), ("24/Dec/2026", .init(year: 2026, month: 12, day: 24)),
            ("24/12/2026 10:15 AM", .init(year: 2026, month: 12, day: 24)),
        ]
        for (s, d) in cases { XCTAssertEqual(StatementImporter.parseDate(s), d, s) }
        XCTAssertNil(StatementImporter.parseDate("31/02/2026"))
        XCTAssertNil(StatementImporter.parseDate("Dec 25 2026"))
        XCTAssertNil(StatementImporter.parseDate("hello"))
    }

    func testCategorizer() {
        XCTAssertEqual(Categorizer.categorize("swiggy8@ybl", .DEBIT, .PAYMENT), .FOOD)
        XCTAssertEqual(Categorizer.categorize("ZEPTO", .DEBIT, .PAYMENT), .GROCERIES)
        XCTAssertEqual(Categorizer.categorize("9876543210@ybl", .DEBIT, .PAYMENT), .PEOPLE)
        XCTAssertEqual(Categorizer.categorize("Ramesh Kumar", .DEBIT, .PAYMENT), .PEOPLE)
        XCTAssertEqual(Categorizer.categorize("PUBLIC WORKS DEPT", .DEBIT, .PAYMENT), .OTHER)
        XCTAssertEqual(Categorizer.categorize("CRED Club", .DEBIT, .BILL_PAYMENT), .CARD_BILL)
        XCTAssertEqual(Categorizer.categorize("ACME PVT LTD", .CREDIT, .PAYMENT), .INCOME)
        XCTAssertEqual(Categorizer.categorize("AMAZON", .CREDIT, .REFUND), .REFUND)
        XCTAssertEqual(Categorizer.categorize("x", .DEBIT, .PAYMENT, isTransfer: true), .TRANSFER)
        XCTAssertEqual(Categorizer.categorize("Local Shop", .DEBIT, .PAYMENT, overrides: [Similarity.key("local shop"): .SHOPPING]), .SHOPPING)
        XCTAssertEqual(Categorizer.displayName("swiggy8@ybl"), "Swiggy")
        XCTAssertEqual(Categorizer.displayName("rahul.k@okaxis"), "Rahul K")
    }

    func ts(_ y: Int, _ m: Int, _ d: Int, _ h: Int = 12) -> Int64 { StatementImporter.Day(year: y, month: m, day: d).timestamp(hour: h, zone: zone) }

    func tv(_ id: Int64, _ a: Int64, _ d: Direction, _ k: Kind, _ c: PaisaLens.Category, _ m: String, _ t: Int64, excluded: Bool = false) -> TxnView {
        TxnView(id: id, amountPaise: a, direction: d, kind: k, category: c, merchant: m, timestamp: t, excluded: excluded)
    }

    func testInsightsSummaryExcludesTransfersBillsFailed() {
        let txns = [
            tv(1, 50000, .DEBIT, .PAYMENT, .FOOD, "Swiggy", ts(2026, 12, 5)),
            tv(2, 1500000, .DEBIT, .BILL_PAYMENT, .CARD_BILL, "CRED", ts(2026, 12, 6)),
            tv(3, 1000000, .DEBIT, .PAYMENT, .TRANSFER, "Own", ts(2026, 12, 7)),
            tv(4, 30000, .DEBIT, .FAILED, .FOOD, "Zomato", ts(2026, 12, 8)),
            tv(5, 10000, .CREDIT, .REFUND, .REFUND, "Swiggy", ts(2026, 12, 9)),
            tv(6, 8500000, .CREDIT, .PAYMENT, .INCOME, "Acme", ts(2026, 12, 1)),
            tv(7, 99900, .DEBIT, .PAYMENT, .SHOPPING, "Amazon", ts(2026, 12, 10), excluded: true),
        ]
        let s = Insights(zone: zone).summary(txns, YearMonth(2026, 12))
        XCTAssertEqual(s.spentPaise, 50000)
        XCTAssertEqual(s.netSpentPaise, 40000)
        XCTAssertEqual(s.incomePaise, 8500000)
    }

    func testRecurringMonthlySubscription() {
        let txns = (1...4).map { i in tv(Int64(i), 64900, .DEBIT, .PAYMENT, .ENTERTAINMENT, "Netflix", ts(2026, 8 + i, 3)) } +
            [tv(10, 2000, .DEBIT, .PAYMENT, .FOOD, "Chai", ts(2026, 12, 3))]
        let r = Insights(zone: zone).recurring(txns + [tv(11, 64900, .DEBIT, .PAYMENT, .ENTERTAINMENT, "Netflix", ts(2026, 12, 25))])
        XCTAssertEqual(r.count, 1)
        XCTAssertEqual(r.first?.merchant, "Netflix")
        XCTAssertEqual(r.first?.intervalDays, 30)
    }

    func testRandomFoodOrdersAreNotWeekly() {
        let amounts: [Int64] = [41000, 39500, 40200, 38800]
        let txns = amounts.enumerated().map { i, a in tv(Int64(i), a, .DEBIT, .PAYMENT, .FOOD, "Zomato", ts(2026, 11, 1 + i * 7)) }
        XCTAssertTrue(Insights(zone: zone).recurring(txns).isEmpty)
    }

    func testWeekdayAndHourPatterns() {
        // 2026-12-26 is a Saturday.
        let txns = [tv(1, 10000, .DEBIT, .PAYMENT, .FOOD, "A", ts(2026, 12, 26, 23)), tv(2, 5000, .DEBIT, .PAYMENT, .FOOD, "B", ts(2026, 12, 21, 9))]
        let ins = Insights(zone: zone)
        XCTAssertEqual(ins.byWeekday(txns)[.SAT], 10000)
        XCTAssertEqual(ins.byWeekday(txns)[.MON], 5000)
        XCTAssertEqual(ins.byHour(txns)[23], 10000)
        let t = ins.trend(txns, end: YearMonth(2026, 12), months: 6)
        XCTAssertEqual(t.count, 6); XCTAssertEqual(t.first?.0, YearMonth(2026, 7)); XCTAssertEqual(t.last?.1, 15000)
    }

    func testBudgetStatus() {
        let s = Insights(zone: zone).summary([tv(1, 90000, .DEBIT, .PAYMENT, .FOOD, "Swiggy", ts(2026, 12, 5))], YearMonth(2026, 12))
        let b = BudgetStatus.compute(budgets: ["ALL": 100000, "FOOD": 80000], summary: s)
        XCTAssertEqual(b.map(\.key), ["ALL", "FOOD"])
        XCTAssertEqual(b[0].level, 80)
        XCTAssertEqual(b[1].level, 100)
    }

    func testOrderParser() {
        let o = OrderParser.parse("Your Amazon.in order #403-1234567-1234567. Item ₹1,199.00. Order Total: ₹1,299.00", timestamp: 1)
        XCTAssertEqual(o?.amountPaise, 129900)
        XCTAssertEqual(o?.counterparty, "Amazon")
    }

    // MARK: PDF statement text

    func testPdfTextWithRunningBalance() {
        let text = """
            Statement of Account  A/c XXXX1234
            Date Narration Value Dt Withdrawal Deposit Balance
            Opening Balance 11,000.00
            24/12/26 UPI-SWIGGY-swiggy@icici-436512345678 24/12/26 450.00 10,550.00
            25/12/26 NEFT CR-ACME PVT LTD-SALARY 25/12/26 85,000.00 95,550.00
            26/12/26 POS 1234 BIG BAZAAR 1,550.00 Dr 94,000.00
            27/12/26 Something odd without balance
            """
        let rep = PdfStatementParser.parse(fileName: "s.pdf", text: text, accountLast4: "1234", zone: zone)
        XCTAssertEqual(rep.records.count, 3)
        XCTAssertEqual(rep.records[0].direction, .DEBIT); XCTAssertEqual(rep.records[0].amountPaise, 45000)
        XCTAssertEqual(rep.records[0].counterparty, "SWIGGY"); XCTAssertEqual(rep.records[0].ref, "436512345678")
        XCTAssertEqual(rep.records[1].direction, .CREDIT); XCTAssertEqual(rep.records[1].amountPaise, 8500000)
        XCTAssertEqual(rep.records[2].direction, .DEBIT); XCTAssertEqual(rep.records[2].amountPaise, 155000)
        XCTAssertEqual(rep.records[2].balancePaise, 9400000)
        XCTAssertEqual(rep.skippedRows, 1)
    }

    func testPdfAmbiguousRowIsSkippedNotGuessed() {
        let rep = PdfStatementParser.parse(fileName: "s.pdf", text: "24/12/26 SOME SHOP 450.00 10,550.00", zone: zone)
        XCTAssertEqual(rep.records.count, 0)
        XCTAssertEqual(rep.skippedRows, 1)
    }

    // MARK: pasted messages

    func testSplitAndDatePastedMessages() {
        let pasted = """
            Sent Rs.250.00 From HDFC Bank A/C *1234 To SWIGGY On 24/12/26 Ref 436512345678

            Rs.300.00 debited from Kotak Bank a/c XX9876 to zepto@axl on 23-12-26 UPI Ref 436512345699
            Spent Rs.2,000 On HDFC Bank Card 5678 At FLIPKART On 2026-12-22:10:15:00 Bal Rs.48,000
            """
        let parts = MessageText.split(pasted)
        XCTAssertEqual(parts.count, 3)
        let now = ts(2026, 12, 25)
        let d1 = MessageText.date(in: parts[0], zone: zone, now: now)
        XCTAssertEqual(d1?.ts, ts(2026, 12, 24)); XCTAssertEqual(d1?.timeKnown, false)
        let d3 = MessageText.date(in: parts[2], zone: zone, now: now)
        XCTAssertEqual(d3?.ts, StatementImporter.Day(year: 2026, month: 12, day: 22).timestamp(hour: 10, zone: zone) + 15 * 60_000)
        XCTAssertEqual(d3?.timeKnown, true)
        XCTAssertEqual(MessageText.date(in: "Avl bal on 24Dec26", zone: zone, now: now)?.ts, ts(2026, 12, 24))
        // A due date in the future is not the transaction date.
        XCTAssertNil(MessageText.date(in: "due on 30-01-27", zone: zone, now: now))

        let res = MessageIngest.parsePasted(pasted, now: now, zone: zone)
        XCTAssertEqual(res.records.count, 3)
        XCTAssertTrue(res.records.allSatisfy { $0.sender == SmsParser.PASTE_SENDER })
    }
}
