#if DEBUG
import Foundation

/// Synthetic data for simulator screenshots (launch argument -PLDemo). Goes through the real parser
/// and matcher, kept in memory only. Never compiled into Release builds.
enum DemoData {
    @MainActor
    static func seed(_ repo: Repository) {
        let cal = Calendar.current
        let now = Date()
        var refN = 436_512_340_000
        func ref() -> String { refN += 7; return String(refN) }
        func at(_ daysAgo: Int, _ hour: Int, _ minute: Int = 10) -> Int64 {
            let d = cal.date(byAdding: .day, value: -daysAgo, to: now)!
            return Clock.ms(cal.date(bySettingHour: hour, minute: minute, second: 0, of: d)!)
        }
        func sms(_ sender: String, _ body: String, _ ts: Int64) {
            if let e = CardAlerts.parse(sender: sender, body: body, timestamp: ts) { repo.addCardEvent(e) }
            if let r = SmsParser.parse(sender: sender, body: body, timestamp: ts).record { repo.ingest(r) }
        }
        func dueText(_ daysAhead: Int, _ format: String) -> String {
            let f = DateFormatter(); f.locale = Locale(identifier: "en_US_POSIX"); f.dateFormat = format
            return f.string(from: cal.date(byAdding: .day, value: daysAhead, to: now)!)
        }
        func upi(_ amount: String, _ who: String, _ daysAgo: Int, _ hour: Int) {
            sms("AD-HDFCBK", "Sent Rs.\(amount) From HDFC Bank A/C *1234 To \(who) On 24/12/26 Ref \(ref()) Not You? Call 18002586161", at(daysAgo, hour))
        }

        // Six months of history so trends, spikes and subscriptions show up.
        for m in 0..<6 {
            let base = m * 30
            sms("AD-AXISBK", "INR 649.00 debited A/c no. XX1234 UPI/P2M/\(ref())/NETFLIX Not you? SMS BLOCKUPI", at(base + 3, 7))
            sms("VM-HDFCBK", "Rs.85,000.00 credited to A/c XX1234 by NEFT from ACME PVT LTD on 01-12-26. Avl Bal Rs.\(Amounts.format(Int64(1_12_340_50 - m * 4_150_00)).dropFirst())", at(base + 1, 10))
            upi("18000.00", "NOBROKER RENT", base + 2, 9)
            // Airtel went up from ₹1,499 to ₹1,799 this month (shows as a price change in Upcoming).
            upi(m == 0 ? "1799.00" : "1499.00", "AIRTEL", base + 6, 20)
            upi("999.00", "JIO FIBER", base + 26, 10)
            upi("119.00", "SPOTIFY", base + 28, 8)
            if base + 26 > 0 { upi("2200.00", "BESCOM", base + 12, 18) }
            for k in 0..<(m == 0 ? 7 : 4) {
                let d = base + 1 + k * 4
                upi(String(format: "%d.00", 280 + (k * 37 + m * 13) % 240), k % 2 == 0 ? "SWIGGY" : "ZOMATO", d, k % 3 == 0 ? 23 : 21)
            }
            upi(String(format: "%d.00", 900 + m * 40), "ZEPTO", base + 5, 11)
            upi(String(format: "%d.00", 1200 + (m % 3) * 300), "BLINKIT", base + 13, 19)
            sms("BZ-HDFCBK", "Spent Rs.\(2499 + m * 150) On HDFC Bank Card 5678 At AMAZON On 2026-12-24:10:15:00", at(base + 9, 15))
            upi(String(format: "%d.00", 350 + m * 20), "UBER INDIA", base + 7, 9)
            upi("500.00", "Ramesh Kumar", base + 10, 13)
        }
        // This month: a spike in shopping, weekend outing, a refund, a self-transfer, card bill.
        sms("BZ-HDFCBK", "Spent Rs.12,999 On HDFC Bank Card 5678 At FLIPKART On 2026-12-24:10:15:00", at(4, 14))
        sms("AD-SBICRD", "Refund of Rs.499 from AMAZON credited to your SBI Credit Card ending 5678", at(2, 12))
        upi("2450.00", "PVR INOX", 3, 19)
        let r = ref()
        sms("AD-HDFCBK", "Sent Rs.10000.00 From HDFC Bank A/C *1234 To SHUBHAM SAVINGS On 24/12/26 Ref \(r)", at(5, 9))
        sms("AD-SBIINB", "Rs.10,000.00 credited to A/c XX9876 on 24-12-26 by IMPS UPI Ref \(r)", at(5, 9, 11))
        sms("AD-HDFCBK", "Sent Rs.15000.00 From HDFC Bank A/C *1234 To CRED Club On 24/12/26 Ref \(ref())", at(6, 21))
        sms("AD-SBIINB", "Rs.2000 withdrawn from A/c XX9876 at SBI ATM S1AW000123 on 24Dec26. Avl Bal Rs.18,450", at(1, 18))
        sms("JD-KOTAKB", "Rs.1,200.00 debited from Kotak Bank a/c XX3321 to VPA dmart@ybl on 24-12-26. Avl bal Rs.24,560.75", at(3, 17))
        sms("VM-PLUXEE", "Rs. 240.00 spent from Pluxee Meal wallet, card ending 8899 at CAFE COFFEE DAY on 22-12-2026 13:05. Avl bal Rs. 1,960.00", at(2, 13))

        // Two credit cards: ICICI ••4002 statement paid, Axis ••5566 due in 2 days.
        sms("AD-ICICIT", "Your ICICI Bank Credit Card XX4002 limit has been increased to Rs.1,50,000.", at(60, 11))
        sms("AD-ICICIT", "Dear Customer, statement for ICICI Bank Credit Card XX4002 has been sent to your email. Total amount of Rs 23,456.00 or minimum amount of Rs 1,200.00 is due by \(dueText(2, "dd-MMM-yy").uppercased()).", at(18, 9))
        sms("AD-ICICIT", "INR 2,340.00 spent on ICICI Bank Card XX4002 on 20-Oct-26 at IND*AMAZON. Avl Lmt: INR 1,24,204.00. To dispute, call 18002662", at(12, 20))
        sms("AD-ICICIT", "We have received payment of Rs.23,456.00 towards your ICICI Bank Credit Card XX4002. Your available limit is Rs.1,47,660.00.", at(5, 11))
        sms("AD-ICICIT", "INR 8,894.00 spent on ICICI Bank Card XX4002 on 20-Oct-26 at CROMA. Avl Lmt: INR 1,38,766.00. To dispute, call 18002662", at(2, 16))
        sms("AD-AXISBK", "Your Axis Bank Credit Card XX5566 limit has been increased to Rs.1,60,000.", at(90, 11))
        sms("AD-AXISBK", "Axis Bank Credit Card XX5566 statement for \(dueText(-20, "MMM-yy")): Total amount due INR 31,200.00. Minimum amount due INR 1,560.00. Payment due date \(dueText(2, "dd-MM-yyyy")).", at(3, 8))
        sms("AD-AXISBK", "Spent INR 1,049\nAxis Bank Card no. XX5566\n24-12-26 20:15:30 IST\nBOOKMYSHOW\nAvl Limit: INR 1,23,456.00", at(1, 20))
        // A pasted message and a statement row that needs confirming (same day, no name).
        let csv = "Date,Narration,Withdrawal Amt.,Deposit Amt.\n\(dmy(at(8, 12))),ECOM PUR 9876 ONLINE,899.00,\n"
        if let row = StatementImporter.import(fileName: "hdfc.csv", content: csv, accountLast4: "1234").records.first {
            sms("BZ-HDFCBK", "Spent Rs.899 On HDFC Bank Card 1234 At MYNTRA On 2026-12-24:10:15:00", at(8, 16))
            repo.ingest(row)
        }
        repo.addManual(amountPaise: 6000, direction: .DEBIT, who: "Chai stall", timestamp: at(0, 8), category: .FOOD)
        repo.addUnparsed(sender: "AD-YESBNK", timestamp: at(2, 10), body: "Your a/c XX4321 has a txn of INR 1,250 at MERCHANT 8812 (unrecognised format sample)")
        repo.setBudget(nil, 75_000_00)
        repo.setBudget(.FOOD, 6_000_00)
        repo.setBudget(.SHOPPING, 10_000_00)
    }

    /// -PLDemoAccounts: nicknames, a family account marked not mine, a linked debit card, your name.
    @MainActor
    static func seedAccounts(_ repo: Repository) {
        let now = Clock.nowMs()
        func row(_ l4: String, type: AccountType? = nil, nickname: String? = nil, mine: Bool = true, linkedTo: String? = nil) -> AccountRow {
            AccountRow(key: AccountKeys.key(l4), last4: l4, type: type, nickname: nickname, mine: mine, linkedTo: linkedTo.map(AccountKeys.key), createdAt: now)
        }
        repo.saveAccount(row("1234", nickname: "Salary account"))
        repo.saveAccount(row("9876", nickname: "Rainy-day fund"))
        repo.saveAccount(row("3321", nickname: "Mom's account", mine: false))
        repo.saveAccount(row("5678", type: .DEBIT_CARD, linkedTo: "1234"))
        repo.saveAccount(row("5566", nickname: "Axis Ace"))
        repo.addSelfId(SelfId.make("SHUBHAM YADAV")!)
        repo.addSelfId(SelfId.make("shubham@okhdfc")!)
    }

    /// -PLDemoBillPay: the Axis card's ₹31,200 bill paid from the bank through BillDesk, and the
    /// card's "payment received" the next morning. Spending stays the same; the card shows Paid.
    @MainActor
    static func seedBillPayment(_ repo: Repository) {
        let cal = Calendar.current
        func at(_ daysAgo: Int, _ hour: Int) -> Int64 {
            Clock.ms(cal.date(bySettingHour: hour, minute: 5, second: 0, of: cal.date(byAdding: .day, value: -daysAgo, to: Date())!)!)
        }
        for (sender, body, ts) in [
            ("AD-HDFCBK", "Sent Rs.31200.00 From HDFC Bank A/C *1234 To BILLDESK On 24/12/26 Ref 436599990001", at(1, 9)),
            ("AD-AXISBK", "Payment of INR 31,200.00 has been received towards your Axis Bank Credit Card XX5566. Thank you.", at(0, 7)),
        ] {
            if let r = SmsParser.parse(sender: sender, body: body, timestamp: ts).record { repo.ingest(r) }
        }
    }

    /// -PLDemoRecon: two imported statements. SBI ••9876 matches the bank messages and is marked
    /// reconciled; HDFC ••1234 has a skipped row (₹3,000 difference), a row no message had and a
    /// Zomato payment the statement doesn't show.
    @MainActor
    static func seedRecon(_ repo: Repository) {
        let zone = repo.zone
        let today = EpochDay.from(ms: Clock.nowMs(), zone: zone)
        func d(_ ago: Int64) -> String {
            let c = EpochDay.civil(today - ago); return String(format: "%02d/%02d/%04d", c.day, c.month, c.year)
        }
        func save(_ rep: StatementImporter.Report, _ file: String, _ l4: String) -> StatementImport? {
            repo.ingestAll(rep.records)
            let days = rep.records.map { EpochDay.from(ms: $0.timestamp, zone: zone) }
            let id = repo.addStatementImport(StatementImport(id: 0, accountKey: AccountKeys.key(l4), fileName: file, fromDay: days.min(), toDay: days.max(),
                                                             openingPaise: rep.openingPaise, closingPaise: rep.closingPaise, rows: rep.records.count,
                                                             skipped: rep.skippedRows, skippedLines: rep.skippedLines, importedAt: Clock.nowMs()))
            return repo.statementImports[id]
        }
        let sbi = "Date,Narration,Withdrawal Amt.,Deposit Amt.,Closing Balance\n\(d(5)),IMPS CR SHUBHAM YADAV,,10000.00,20450.00\n\(d(1)),ATM WDL S1AW000123,2000.00,,18450.00\n"
        if let s = save(StatementImporter.import(fileName: "SBI_statement.csv", content: sbi, accountLast4: "9876", zone: zone), "SBI_statement.csv", "9876"),
           let to = s.toDay {
            // The user answered "Same payment?" for the statement row without a reference.
            let ids = Set(repo.txns.values.filter { $0.accountLast4 == "9876" }.map(\.id))
            for rv in repo.openReviews where ids.contains(rv.txnId) || ids.contains(rv.otherTxnId) { repo.resolveReview(rv.id, accept: true) }
            repo.markReconciled(accountKey: "acct:9876", throughDay: to, closingPaise: s.closingPaise)
        }
        let hdfc = """
        HDFC BANK Statement of Account A/c XXXXXXXX1234
        Date Narration Withdrawal Deposit Balance
        Opening Balance 60,000.00
        \(d(6)) UPI-CRED CLUB-cred@axisb 15,000.00 45,000.00
        \(d(6)) UPI-AIRTEL-airtel@ybl 1,799.00 43,201.00
        \(d(5)) UPI-SHUBHAM SAVINGS 10,000.00 33,201.00
        \(d(5)) UPI-ZEPTO-zepto@ybl 900.00 32,301.00
        \(d(5)) IMPS CHG GST 5.90 32,295.10
        \(d(5)) ATM WDL NWD 3,000 SPCNA0921
        Closing Balance 29,295.10
        """
        _ = save(PdfStatementParser.parse(fileName: "HDFC_Dec.pdf", text: hdfc, accountLast4: "1234", zone: zone), "HDFC_Dec.pdf", "1234")
    }

    /// -PLScreen recon | reconClean | reconSetup (after -PLDemoRecon).
    @MainActor
    static func reconRoutes(_ name: String?, model: AppModel) -> [MoneyRoute]? {
        func report(_ key: String) -> [MoneyRoute]? {
            guard let s = model.repo.statementImports(for: key).first, let r = model.reconRequest(statementId: s.id) else { return nil }
            return [.accounts, .reconReport(r)]
        }
        switch name {
        case "recon": return report("acct:1234")
        case "reconClean": return report("acct:9876")
        case "reconSetup": return [.accounts, .reconcile("acct:1234")]
        default: return nil
        }
    }

    // MARK: on-device AI (screenshots: the simulator's model can't be relied on)

    static let skippedHinglish = "Aapke khate XX1234 se Rs 450.00 kat gaye, SWIGGY ko. Ref 436512349911 -HDFC Bank"
    static let skippedForeign = "USD 11.80 spent on HDFC Bank Card x5678 at OPENAI *CHATGPT. Avl Lmt: INR 1,23,000.00"
    static let skippedSample = "Your a/c XX4321 has a txn of INR 1,250 at MERCHANT 8812 (unrecognised format sample)"

    /// -PLAIFake: two more skipped messages.
    @MainActor
    static func seedSkipped(_ repo: Repository) {
        let now = Clock.nowMs()
        repo.addUnparsed(sender: "AD-HDFCBK", timestamp: now - 3 * 3_600_000, body: skippedHinglish)
        repo.addUnparsed(sender: "AD-HDFCBK", timestamp: now - 26 * 3_600_000, body: skippedForeign)
    }

    /// Canned model answers; the real validation still runs on them. The foreign-currency one
    /// "reads" the card limit as the amount and is rejected.
    static var fakeAIReader: FakeMessageReader {
        var reader = FakeMessageReader(state: .available, answers: [
            skippedHinglish: AICandidate(isTransaction: true, amount: "450.00", direction: "DEBIT", merchant: "Swiggy", date: nil,
                                         accountLast4: "1234", kind: "payment", confidence: 0.86),
            skippedForeign: AICandidate(isTransaction: true, amount: "1,23,000.00", direction: "DEBIT", merchant: "OpenAI", date: nil,
                                        accountLast4: "5678", kind: "payment", confidence: 0.7),
            skippedSample: AICandidate(isTransaction: true, amount: "1,250", direction: "DEBIT", merchant: "MERCHANT 8812", date: nil,
                                       accountLast4: "4321", kind: "payment", confidence: 0.9),
        ])
        reader.pairAnswers = [
            ["Sent Rs.742.00 From HDFC Bank A/C *1234 To SHARMA STORES On 24/12/26", duplicateRow("UPI-SS RETAIL VENTURES-PAYMENT")]:
                AIPairOpinion(samePayment: "yes", sameMerchant: "yes", confidence: 0.82, reason: "merchant legal name"),
            ["Sent Rs.318.00 From HDFC Bank A/C *1234 To GUPTA DAIRY On 24/12/26", duplicateRow("POS CITY MART 77")]:
                AIPairOpinion(samePayment: "no", sameMerchant: "no", confidence: 0.77, reason: "different merchant"),
        ]
        return reader
    }

    /// -PLDemoDuplicates: a statement row the rules can't decide about (-PLAIFake answers for it),
    /// and a split pair "Check for duplicates" hasn't seen.
    @MainActor
    static func seedDuplicates(_ repo: Repository) {
        func at(_ daysAgo: Int, _ hour: Int) -> Int64 {
            let cal = Calendar.current
            return Clock.ms(cal.date(bySettingHour: hour, minute: 12, second: 0, of: cal.date(byAdding: .day, value: -daysAgo, to: Date())!)!)
        }
        func sms(_ who: String, _ amount: String, _ last4: String, _ ts: Int64) {
            let body = "Sent Rs.\(amount) From HDFC Bank A/C *\(last4) To \(who) On 24/12/26"
            if let r = SmsParser.parse(sender: "AD-HDFCBK", body: body, timestamp: ts).record { repo.ingest(r) }
        }
        func row(_ narration: String, _ amount: Int64, _ last4: String, _ ts: Int64) {
            repo.ingest(StatementImporter.record(fileName: "hdfc.csv", desc: narration, amount: amount, direction: .DEBIT, ts: ts,
                                                 ref: nil, accountLast4: last4, balance: nil, rowText: duplicateRow(narration)))
        }
        sms("SHARMA STORES", "742.00", "1234", at(2, 19))
        row("UPI-SS RETAIL VENTURES-PAYMENT", 742_00, "1234", at(2, 12))
        sms("GUPTA DAIRY", "318.00", "1234", at(1, 8))
        row("POS CITY MART 77", 318_00, "1234", at(1, 12))
        // Card 7788 draws from account 1234; linked after both copies arrived, so only a re-check sees them.
        sms("BLUE TOKAI", "529.00", "7788", at(3, 10))
        row("UPI-BLUE TOKAI COFFEE-PAYMENT", 529_00, "1234", at(3, 12))
        // The same, with the balance on both sides: merged without asking.
        let body = "Sent Rs.264.00 From HDFC Bank A/C *7788 To THIRD WAVE On 24/12/26 Avl Bal Rs.40,000.00"
        if let r = SmsParser.parse(sender: "AD-HDFCBK", body: body, timestamp: at(4, 10)).record { repo.ingest(r) }
        repo.ingest(StatementImporter.record(fileName: "hdfc.csv", desc: "UPI-THIRD WAVE ROASTERS-PAYMENT", amount: 264_00, direction: .DEBIT,
                                             ts: at(4, 12), ref: nil, accountLast4: "1234", balance: 40_000_00,
                                             rowText: duplicateRow("UPI-THIRD WAVE ROASTERS-PAYMENT")))
        // Two real payments a day apart: the balances show it ("No duplicates found").
        for (daysAgo, balance) in [(6, "8,450.00"), (5, "8,000.00")] {
            let body = "Sent Rs.450.00 From HDFC Bank A/C *4455 To SWIGGY On 24/12/26 Avl Bal Rs.\(balance)"
            if let r = SmsParser.parse(sender: "AD-HDFCBK", body: body, timestamp: at(daysAgo, 13)).record { repo.ingest(r) }
        }
        var card = AccountRow(key: AccountKeys.key("7788"), last4: "7788", bank: "HDFC Bank", type: .DEBIT_CARD, createdAt: Clock.nowMs())
        card.linkedTo = AccountKeys.key("1234")
        repo.saveAccount(card)
    }

    /// The transaction a "Why this?" screenshot is about.
    @MainActor
    static func explainSubject(_ screen: String, _ repo: Repository) -> Int64? {
        repo.allTxns.first { t in
            switch screen {
            case "whyMerged": Set(repo.records(of: t.id).map(\.p.source)).isSuperset(of: [.SMS, .STATEMENT])
            case "whyTransfer": t.category == .TRANSFER && t.direction == .DEBIT && t.transferPeerId != nil
            case "whyBill": t.category == .CARD_BILL && t.direction == .DEBIT && t.transferPeerId != nil
            case "dupFound": !repo.checkDuplicates(t.id).suspects.isEmpty && t.counterparty == "BLUE TOKAI"
            default: t.accountLast4 == "4455"
            }
        }?.id
    }

    static func duplicateRow(_ narration: String) -> String { "24/12/2026  \(narration)  debit" }

    /// -PLDemoHidden: a few dismissals so the "Hidden …" rows and lists show.
    @MainActor
    static func seedHidden(_ repo: Repository) {
        let today = EpochDay.from(ms: Clock.nowMs(), zone: .current)
        repo.dismiss("spotify", kind: .NOT_BILL)
        repo.dismiss(DismissalKeys.skip("jiofiber", day: today + 4), kind: .SKIP, untilEpochDay: today + 11)
        repo.dismiss(DismissalKeys.account("3321"), kind: .HIDE_ACCOUNT)
        repo.dismiss(DismissalKeys.card("4002"), kind: .HIDE_CARD)
    }

    private static func dmy(_ ms: Int64) -> String {
        let f = DateFormatter(); f.dateFormat = "dd/MM/yyyy"; return f.string(from: Clock.date(ms))
    }
}
#endif

#if DEBUG
/// -PLScreen drill… : opens a drill-down taken from the live summaries (screenshots; simctl can't tap).
/// Overview: drillHero drillCategory drillMerchant drillLate drillAccount drillUpcoming drillCard.
/// Insights (-PLTab insights): drillMonthWeekday drillMonthNight drillPatAvg drillPatMerchant drillPatHabit.
@MainActor
enum DemoDrill {
    static func filter(_ name: String?, model: AppModel, insightsTab: Bool = false) -> TxnFilter? {
        guard let name, name.hasPrefix("drill") else { return nil }
        let onInsights = name.hasPrefix("drillMonth") || name.hasPrefix("drillPat")
        guard onInsights == insightsTab else { return nil }
        let views = model.repo.views
        let ins = Insights()
        let s = ins.summary(views, model.month)
        let notes = ins.insights(views, now: model.month)
        let o = Patterns().overview(views, end: YearMonth.now(), months: 6)
        let cards = model.cardSummaries
        switch name {
        case "drillHero": return s.spentFilter
        case "drillCategory": return s.byCategory.first.map { s.categoryFilter($0.0) }
        case "drillMerchant": return s.topMerchants.first.map { s.merchantFilter($0.0) }
        case "drillLate": return notes.first { $0.emoji == "🌙" }?.filter ?? ins.lateNightFilter(model.month)
        case "drillAccount": return model.balances(cards: cards).accounts.first?.filter
        case "drillUpcoming": return model.upcoming(cards: cards).first { !$0.isCardBill }?.history
        case "drillCard": return cards.first?.cycleFilter
        case "drillMonthWeekday": return ins.weekdayFilter(model.month, .SAT)
        case "drillMonthNight": return ins.dayPartFilter(model.month, .night)
        case "drillPatAvg": return o.avgSpendFilter
        case "drillPatMerchant": return o.merchants.first.map(o.merchantFilter)
        case "drillPatHabit": return o.smallFilter
        default: return nil
        }
    }
}
#endif
