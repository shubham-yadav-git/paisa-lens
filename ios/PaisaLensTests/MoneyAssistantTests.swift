import XCTest
import UserNotifications
@testable import PaisaLens

/// Balances, credit-card status, upcoming bills and reminder planning (docs/specs/money-assistant.md).
final class MoneyAssistantTests: XCTestCase {
    let zone = TimeZone(identifier: "Asia/Kolkata")!
    let DAY: Int64 = 86_400_000
    /// 25 Dec 2026, 12:00 IST.
    var now: Int64 { EpochDay.ms(EpochDay.of(year: 2026, month: 12, day: 25), hour: 12, zone: zone) }
    var today: Int64 { EpochDay.of(year: 2026, month: 12, day: 25) }

    // MARK: helpers

    func rec(_ sender: String, _ last4: String?, _ bal: Int64?, _ ts: Int64, raw: String = "", channel: Channel = .UPI) -> ParsedRecord {
        ParsedRecord(source: .SMS, sender: sender, timestamp: ts, amountPaise: 100, direction: .DEBIT, channel: channel,
                     accountLast4: last4, balancePaise: bal, rawHash: UUID().uuidString, raw: raw)
    }

    var nextId: Int64 = 0
    func txn(_ amount: Int64, _ dir: Direction, _ kind: Kind, _ ts: Int64, last4: String? = nil, cp: String? = nil, excluded: Bool = false) -> TxnEntity {
        nextId += 1
        return TxnEntity(id: nextId, amountPaise: amount, direction: dir, kind: kind, channel: .CARD, timestamp: ts, counterparty: cp,
                         category: .SHOPPING, accountLast4: last4, ref: nil, timeKnown: true, excluded: excluded)
    }

    func statement(_ last4: String, total: Int64, due: Int64?, at ts: Int64, issuer: String = "HDFC", min: Int64? = nil) -> CardEvent {
        CardEvent(cardLast4: last4, issuer: issuer, type: .STATEMENT, amountPaise: total, minDuePaise: min, dueDate: due, timestamp: ts, rawHash: UUID().uuidString)
    }

    func limit(_ last4: String, _ type: CardEventType, _ amount: Int64, at ts: Int64) -> CardEvent {
        CardEvent(cardLast4: last4, issuer: "HDFC", type: type, amountPaise: amount, timestamp: ts, rawHash: UUID().uuidString)
    }

    func view(_ merchant: String, _ amount: Int64, _ ts: Int64) -> TxnView {
        nextId += 1
        return TxnView(id: nextId, amountPaise: amount, direction: .DEBIT, kind: .PAYMENT, category: .BILLS, merchant: merchant, timestamp: ts)
    }

    // MARK: bank names

    func testBankNameMapping() {
        let cases: [(String, String)] = [
            ("HDFCBK", "HDFC"), ("AD-HDFCBK", "HDFC"), ("JD-SBIUPI-S", "SBI"), ("VM-SBIINB", "SBI"), ("CBSSBI-T", "SBI"),
            ("AD-ICICIB", "ICICI"), ("ICICIT", "ICICI"), ("AX-AXISBK-P", "Axis"), ("KOTAKB", "Kotak"), ("PNBSMS", "PNB"),
            ("BOBTXN", "Bank of Baroda"), ("CANBNK", "Canara"), ("UNIONB", "Union"), ("INDUSB", "IndusInd"), ("YESBNK", "Yes"),
            ("FEDBNK", "Federal"), ("AUBANK", "AU"), ("IDBIBK", "IDBI"), ("BOIIND", "Bank of India"), ("IDFCFB", "IDFC FIRST"),
            ("PAYTMB", "Paytm Payments Bank"), ("VM-PLUXEE", "Pluxee"), ("AD-SODEXO", "Pluxee"), ("ZETA", "Zeta"), ("AD-ZETAAP", "Zeta"),
            ("VM-SBICRD", "SBI Card"), ("AMEXIN", "Amex"), ("AD-HSBCIN", "HSBC"), ("ONECRD", "OneCard"), ("RBLCRD", "RBL"),
            ("AD-XYZBNK", "XYZBNK"), ("vm-newbnk-s", "NEWBNK"),
        ]
        for (s, want) in cases { XCTAssertEqual(Banks.name(sender: s), want, s) }
        XCTAssertTrue(Banks.isMealCard("Pluxee")); XCTAssertTrue(Banks.isMealCard("Zeta")); XCTAssertFalse(Banks.isMealCard("HDFC"))
        // iOS: no sender → from the text.
        XCTAssertEqual(Banks.displayName(sender: "IOSMSG", body: "Sent Rs.1 From HDFC Bank A/C *1234"), "HDFC")
        XCTAssertEqual(Banks.displayName(sender: "PASTED", body: "Rs.1 debited from a/c XX1"), "Account")
        XCTAssertEqual(Banks.displayName(sender: "AD-AXISBK", body: "HDFC"), "Axis")
    }

    // MARK: balances

    func testBalancesNewestWinsStaleHiddenNetWorth() {
        let recs = [
            rec("AD-HDFCBK", "1234", 50_000_00, now - 5 * DAY),
            rec("AD-HDFCBK", "1234", 40_000_00, now - 2 * DAY),
            rec("AD-HDFCBK", "1234", nil, now - 1 * DAY),          // no balance: ignored
            rec("VM-SBIINB", "9876", 9_000_00, now - 61 * DAY),    // stale
            rec("JD-KOTAKB", "3321", 12_000_00, now - 60 * DAY + 1000),
            rec("AD-HDFCBK", "5678", 1_00_000_00, now - DAY, channel: .CARD),  // a credit card's "Bal"
            rec("VM-PLUXEE", "8899", 1_960_00, now - DAY),
            rec("AD-HDFCBK", nil, 7_00, now),
        ]
        let b = Balances.compute(records: recs, cardLast4s: ["5678"], cardDuesPaise: 10_000_00, now: now)
        XCTAssertEqual(b.accounts.map(\.last4), ["1234", "3321"])
        XCTAssertEqual(b.accounts[0].balancePaise, 40_000_00)
        XCTAssertEqual(b.accounts[0].asOf, now - 2 * DAY)
        XCTAssertEqual(b.accounts[0].bank, "HDFC")
        XCTAssertEqual(b.mealCards.map(\.bank), ["Pluxee"])
        XCTAssertEqual(b.bankTotalPaise, 52_000_00)
        XCTAssertEqual(b.netWorthPaise, 42_000_00)

        let none = Balances.compute(records: [rec("VM-PLUXEE", "8899", 100, now)], now: now)
        XCTAssertNil(none.netWorthPaise)
        XCTAssertEqual(none.mealCards.count, 1)
    }

    func testBalanceAgeLabel() {
        XCTAssertEqual(Balances.ageLabel(asOf: now - 3600_000, now: now, zone: zone), "as of today")
        XCTAssertEqual(Balances.ageLabel(asOf: now - DAY, now: now, zone: zone), "as of yesterday")
        XCTAssertEqual(Balances.ageLabel(asOf: now - 3 * DAY, now: now, zone: zone), "as of 3 days ago")
    }

    // MARK: cards

    func testStatusRule() {
        XCTAssertEqual(Cards.status(totalDuePaise: 1000_00, paidPaise: 1000_00), .paid)
        XCTAssertEqual(Cards.status(totalDuePaise: 1000_00, paidPaise: 1200_00), .paid)
        XCTAssertEqual(Cards.status(totalDuePaise: 1000_00, paidPaise: 400_00), .partlyPaid(400_00))
        XCTAssertEqual(Cards.status(totalDuePaise: 1000_00, paidPaise: 0), .due)
        XCTAssertEqual(Cards.status(totalDuePaise: 0, paidPaise: 0), .paid)
    }

    func testCardPaidPartlyAndDue() {
        let st = now - 10 * DAY
        let events = [
            statement("5678", total: 18_240_50, due: today + 11, at: st),
            statement("4002", total: 23_456_00, due: today + 5, at: st + 3 * DAY, issuer: "ICICI"),
            statement("1111", total: 5_000_00, due: today + 2, at: st, issuer: "Axis"),
        ]
        let txns = [
            // 5678: card reports the payment (credit) and the bank reports it (debit to CRED): counted once.
            txn(18_240_50, .CREDIT, .BILL_PAYMENT, st + DAY, last4: "5678"),
            txn(18_240_50, .DEBIT, .BILL_PAYMENT, st + DAY, last4: "1234", cp: "CRED Club"),
            // 4002: a partial payment from the bank naming the issuer.
            txn(10_000_00, .DEBIT, .BILL_PAYMENT, st + 4 * DAY, last4: "1234", cp: "ICICI Bank Credit Card"),
            // Before the statement: doesn't count.
            txn(5_000_00, .CREDIT, .BILL_PAYMENT, st - DAY, last4: "1111"),
            // Not a bill payment / excluded: doesn't count.
            txn(5_000_00, .DEBIT, .PAYMENT, st + DAY, last4: "1234", cp: "Axis store"),
            txn(5_000_00, .CREDIT, .BILL_PAYMENT, st + DAY, last4: "1111", excluded: true),
        ]
        let cards = Cards.summaries(events: events, txns: txns, now: now, zone: zone)
        let by = Dictionary(uniqueKeysWithValues: cards.map { ($0.last4, $0) })
        XCTAssertEqual(by["5678"]?.status, .paid)
        XCTAssertEqual(by["5678"]?.remainingPaise, 0)
        // No credit on 4002 itself, so bank debits naming ICICI (or CRED) after its statement count.
        XCTAssertEqual(by["4002"]?.status, .partlyPaid(10_000_00))
        XCTAssertEqual(by["4002"]?.remainingPaise, 13_456_00)
        XCTAssertEqual(by["1111"]?.status, .due)
        XCTAssertEqual(by["1111"]?.daysLeft, 2)
        XCTAssertEqual(by["1111"]?.remainingPaise, 5_000_00)
        // Unpaid with the nearest due date first.
        XCTAssertEqual(cards.map(\.last4), ["1111", "4002", "5678"])
        XCTAssertEqual(Cards.duesPaise(cards), 5_000_00 + 13_456_00)
    }

    func testLaterDueReminderDoesNotUndoPaid() {
        let st = now - 10 * DAY
        let events = [
            statement("4455", total: 4_500_00, due: today + 3, at: st, issuer: "Kotak", min: 225_00),
            statement("4455", total: 4_500_00, due: today + 3, at: st + 5 * DAY, issuer: "Kotak"),   // reminder after payment
        ]
        let t = [txn(4_500_00, .CREDIT, .BILL_PAYMENT, st + 2 * DAY, last4: "4455")]
        let c = Cards.summaries(events: events, txns: t, now: now, zone: zone)[0]
        XCTAssertEqual(c.status, .paid)
        XCTAssertEqual(c.statement?.timestamp, st)
    }

    func testUnknownIssuerDoesNotMatchEveryCardPayment() {
        let st = now - 3 * DAY
        let ev = [CardEvent(cardLast4: "1111", issuer: "Card", type: .STATEMENT, amountPaise: 1_000_00, dueDate: today + 3, timestamp: st, rawHash: "x")]
        let t = [txn(1_000_00, .DEBIT, .BILL_PAYMENT, st + DAY, last4: "1234", cp: "Credit card bill")]
        XCTAssertEqual(Cards.summaries(events: ev, txns: t, now: now, zone: zone).first?.status, .due)
    }

    func testBankAccountSharingACardsLast4StillShows() {
        var bank = rec("AD-HDFCBK", "5678", 20_000_00, now - DAY); bank.channel = .UPI
        var card = rec("AD-HDFCBK", "5678", 99_000_00, now); card.channel = .CARD
        let b = Balances.compute(records: [bank, card], cardLast4s: ["5678"], now: now)
        XCTAssertEqual(b.accounts.map(\.balancePaise), [20_000_00])
    }

    func testUnrelatedBigOrderIsNotAPriceChange() {
        var views: [TxnView] = []
        for k in 1..<5 { views.append(view("AMAZON PRIME", 179_00, now - Int64(6 + 30 * k) * DAY)) }
        views.append(view("AMAZON PRIME", 5_000_00, now - 6 * DAY))
        views.append(view("AMAZON PRIME", 179_00, now - 5 * DAY))
        let rec = Insights(zone: zone).recurring(views)
        let items = Upcoming.items(recurring: rec, txns: views, cards: [], now: now, zone: zone)
        XCTAssertEqual(items.count, 1)
        XCTAssertNil(items[0].priceChange)
    }

    func testReminderRequestIsOneShotAt10() {
        let day = EpochDay.of(year: 2030, month: 3, day: 14)
        let r = PlannedReminder(id: "pl.bill.card.5566.\(day).d1", title: "t", body: "b", day: day, hour: 10)
        let req = BillReminders.request(for: r, zone: zone)
        XCTAssertEqual(req.identifier, r.id)
        let trig = req.trigger as! UNCalendarNotificationTrigger
        XCTAssertFalse(trig.repeats)
        XCTAssertEqual(trig.dateComponents.hour, 10)
        XCTAssertEqual(trig.dateComponents.day, 14)
        XCTAssertEqual(trig.nextTriggerDate().map { Clock.ms($0) }, EpochDay.ms(day, hour: 10, zone: zone))
    }

    func testCredMatchIsAWord() {
        let st = now - 3 * DAY
        let ev = [statement("4455", total: 4_500_00, due: today + 3, at: st, issuer: "Kotak")]
        let t = [txn(4_500_00, .DEBIT, .BILL_PAYMENT, st + DAY, last4: "1234", cp: "Credit card bill")]
        XCTAssertEqual(Cards.summaries(events: ev, txns: t, now: now, zone: zone).first?.status, .due)
        let sbi = [statement("1234", total: 9_876_00, due: today + 3, at: st, issuer: "SBI Card")]
        let t2 = [txn(9_876_00, .DEBIT, .BILL_PAYMENT, st + DAY, last4: "9999", cp: "SBI Card payment")]
        XCTAssertEqual(Cards.summaries(events: sbi, txns: t2, now: now, zone: zone).first?.status, .paid)
    }

    func testCycleSpendAndUtilisation() {
        let st = now - 10 * DAY
        let events = [
            statement("5678", total: 1_000_00, due: today + 5, at: st),
            limit("5678", .CREDIT_LIMIT, 3_00_000_00, at: st - 100 * DAY),
            limit("5678", .LIMIT, 2_00_000_00, at: st - DAY),
            limit("5678", .LIMIT, 2_40_000_00, at: st + DAY), // newest wins
            limit("7788", .LIMIT, 1_48_150_00, at: st),      // no credit limit: utilisation hidden
        ]
        let txns = [
            txn(499_00, .DEBIT, .PAYMENT, st + DAY, last4: "5678"),
            txn(1_850_00, .DEBIT, .PAYMENT, st + 2 * DAY, last4: "5678"),
            txn(9_999_00, .DEBIT, .PAYMENT, st - DAY, last4: "5678"),         // previous cycle
            txn(100_00, .CREDIT, .REFUND, st + DAY, last4: "5678"),           // not a payment debit
            txn(300_00, .DEBIT, .PAYMENT, st + DAY, last4: "5678", excluded: true),
            txn(700_00, .DEBIT, .PAYMENT, now - 20 * DAY, last4: "7788"),
            txn(900_00, .DEBIT, .PAYMENT, now - 31 * DAY, last4: "7788"),     // older than 30 days
        ]
        let by = Dictionary(uniqueKeysWithValues: Cards.summaries(events: events, txns: txns, now: now, zone: zone).map { ($0.last4, $0) })
        XCTAssertEqual(by["5678"]?.cycleSpendPaise, 2_349_00)
        XCTAssertEqual(by["5678"]?.utilisation ?? -1, 0.2, accuracy: 0.0001)
        XCTAssertEqual(by["5678"]?.availableLimitPaise, 2_40_000_00)
        XCTAssertNil(by["7788"]?.utilisation)
        XCTAssertNil(by["7788"]?.status)
        XCTAssertEqual(by["7788"]?.cycleSpendPaise, 700_00)
        XCTAssertNil(Cards.utilisation(creditLimitPaise: 0, availableLimitPaise: 0))
    }

    // MARK: upcoming

    func testPriceChangeThresholds() {
        XCTAssertEqual(Upcoming.priceChange(previousPaise: 199_00, latestPaise: 249_00), PriceChange(fromPaise: 199_00, toPaise: 249_00))
        XCTAssertNil(Upcoming.priceChange(previousPaise: 199_00, latestPaise: 205_00))       // 3%
        XCTAssertNil(Upcoming.priceChange(previousPaise: 100_00, latestPaise: 109_00))       // 9% but ₹9
        XCTAssertNotNil(Upcoming.priceChange(previousPaise: 100_00, latestPaise: 110_00))    // 10%, ₹10
        XCTAssertNil(Upcoming.priceChange(previousPaise: 1000_00, latestPaise: 1049_00))     // 4.9%
        XCTAssertEqual(Upcoming.priceChange(previousPaise: 649_00, latestPaise: 499_00)?.label, "Price went down ₹649 → ₹499")
        XCTAssertEqual(Upcoming.priceChange(previousPaise: 1499_00, latestPaise: 1799_00)?.label, "Price went up ₹1,499 → ₹1,799")
    }

    func testGrouping() {
        // Today is 25 Dec.
        XCTAssertEqual(Upcoming.group(days: -3, dueDay: today - 3, today: today), .thisWeek)
        XCTAssertEqual(Upcoming.group(days: 6, dueDay: today + 6, today: today), .thisWeek)   // 31 Dec
        let jan5 = EpochDay.of(year: 2027, month: 1, day: 5)
        XCTAssertEqual(Upcoming.group(days: Int(jan5 - today), dueDay: jan5, today: today), .nextMonth)
        let mid = EpochDay.of(year: 2026, month: 12, day: 10)
        let midToday = EpochDay.of(year: 2026, month: 12, day: 1)
        XCTAssertEqual(Upcoming.group(days: 9, dueDay: mid, today: midToday), .laterThisMonth)
        XCTAssertTrue(Upcoming.inWindow(-7)); XCTAssertFalse(Upcoming.inWindow(-8))
        XCTAssertTrue(Upcoming.inWindow(35)); XCTAssertFalse(Upcoming.inWindow(36))
    }

    func testUpcomingWindowPriceRiseAndCards() {
        var views: [TxnView] = []
        // Netflix monthly, last paid 27 days ago → due in 3 days.
        for k in 0..<4 { views.append(view("NETFLIX", 649_00, now - Int64(27 + 30 * k) * DAY)) }
        // Airtel 1,499 for months, then 1,799 (20% rise, outside recurring's 10% band) 6 days ago.
        for k in 1..<5 { views.append(view("AIRTEL", 1499_00, now - Int64(6 + 30 * k) * DAY)) }
        views.append(view("AIRTEL", 1799_00, now - 6 * DAY))
        // Rent last paid 70 days ago: overdue by 10 days → outside the window.
        for k in 0..<3 { views.append(view("NOBROKER RENT", 18_000_00, now - Int64(70 + 30 * k) * DAY)) }
        // Gym: 3 months, last paid 35 days ago → 5 days overdue, kept.
        for k in 0..<3 { views.append(view("CULT FIT", 1_200_00, now - Int64(35 + 30 * k) * DAY)) }
        let rec = Insights(zone: zone).recurring(views)
        let cards = [
            CardSummary(last4: "5566", issuer: "Axis", statement: statement("5566", total: 31_200_00, due: today + 2, at: now - 3 * DAY),
                        status: .due, paidPaise: 0, remainingPaise: 31_200_00, daysLeft: 2, cycleSpendPaise: 0,
                        creditLimitPaise: nil, availableLimitPaise: nil, utilisation: nil),
            CardSummary(last4: "4002", issuer: "ICICI", statement: statement("4002", total: 1_000_00, due: today + 4, at: now - 9 * DAY),
                        status: .paid, paidPaise: 1_000_00, remainingPaise: 0, daysLeft: 4, cycleSpendPaise: 0,
                        creditLimitPaise: nil, availableLimitPaise: nil, utilisation: nil),
            CardSummary(last4: "1234", issuer: "SBI Card", statement: statement("1234", total: 2_000_00, due: today + 40, at: now - 1 * DAY),
                        status: .due, paidPaise: 0, remainingPaise: 2_000_00, daysLeft: 40, cycleSpendPaise: 0,
                        creditLimitPaise: nil, availableLimitPaise: nil, utilisation: nil),
        ]
        let items = Upcoming.items(recurring: rec, txns: views, cards: cards, now: now, zone: zone)
        XCTAssertEqual(items.map(\.title), ["CULT FIT", "Axis card ••5566", "NETFLIX", "AIRTEL"])
        let by = Dictionary(uniqueKeysWithValues: items.map { ($0.title, $0) })
        XCTAssertEqual(by["CULT FIT"]?.days, -5)
        XCTAssertEqual(by["NETFLIX"]?.days, 3)
        XCTAssertEqual(by["NETFLIX"]?.group, .thisWeek)
        XCTAssertNil(by["NETFLIX"]?.priceChange)
        // Airtel follows the newest payment: due in 24 days (18 Jan), price change flagged.
        XCTAssertEqual(by["AIRTEL"]?.days, 24)
        XCTAssertEqual(by["AIRTEL"]?.group, .nextMonth)
        XCTAssertEqual(by["AIRTEL"]?.amountPaise, 1799_00)
        XCTAssertEqual(by["AIRTEL"]?.priceChange, PriceChange(fromPaise: 1499_00, toPaise: 1799_00))
        XCTAssertEqual(by["Axis card ••5566"]?.amountPaise, 31_200_00)
        XCTAssertEqual(Upcoming.headline(items), "3 bills due this week · \(Amounts.format(1_200_00 + 31_200_00 + 649_00))")
        XCTAssertNil(Upcoming.headline([]))
    }

    // MARK: reminders

    func testReminderPlan() {
        let card = CardSummary(last4: "5566", issuer: "Axis", statement: statement("5566", total: 31_200_00, due: today + 5, at: now - DAY, min: 1_560_00),
                               status: .partlyPaid(1_000_00), paidPaise: 1_000_00, remainingPaise: 30_200_00, daysLeft: 5, cycleSpendPaise: 0,
                               creditLimitPaise: nil, availableLimitPaise: nil, utilisation: nil)
        let soon = CardSummary(last4: "4455", issuer: "Kotak", statement: statement("4455", total: 4_500_00, due: today + 2, at: now - DAY),
                               status: .due, paidPaise: 0, remainingPaise: 4_500_00, daysLeft: 2, cycleSpendPaise: 0,
                               creditLimitPaise: nil, availableLimitPaise: nil, utilisation: nil)
        let paid = CardSummary(last4: "4002", issuer: "ICICI", statement: statement("4002", total: 1_000_00, due: today + 5, at: now - DAY),
                               status: .paid, paidPaise: 1_000_00, remainingPaise: 0, daysLeft: 5, cycleSpendPaise: 0,
                               creditLimitPaise: nil, availableLimitPaise: nil, utilisation: nil)
        let up = [
            UpcomingItem(id: "sub.netflix", title: "NETFLIX", amountPaise: 649_00, dueDay: today + 3, days: 3, group: .thisWeek, cardLast4: nil, intervalDays: 30, priceChange: nil),
            UpcomingItem(id: "sub.spotify", title: "SPOTIFY", amountPaise: 99_00, dueDay: today + 3, days: 3, group: .thisWeek, cardLast4: nil, intervalDays: 30, priceChange: nil),
            UpcomingItem(id: "sub.gym", title: "GYM", amountPaise: 1_200_00, dueDay: today + 1, days: 1, group: .thisWeek, cardLast4: nil, intervalDays: 30, priceChange: nil),
        ]
        // now is 12:00, so reminders for today (10:00) are already past.
        let plan = ReminderPlan.plan(cards: [card, soon, paid], upcoming: up, now: now, zone: zone)
        XCTAssertEqual(plan.map(\.id), [
            "pl.bill.card.4455.\(today + 2).d1",
            "pl.bill.sub.netflix.\(today + 3)",
            "pl.bill.card.5566.\(today + 5).d3",
            "pl.bill.card.5566.\(today + 5).d1",
        ].sorted { a, b in
            let da = plan.first { $0.id == a }!.day, db = plan.first { $0.id == b }!.day
            return da != db ? da < db : a < b
        })
        XCTAssertEqual(plan.count, 4)
        let d3 = plan.first { $0.id.hasSuffix("5566.\(today + 5).d3") }!
        XCTAssertEqual(d3.day, today + 2)
        XCTAssertEqual(d3.hour, 10)
        XCTAssertEqual(d3.title, "Axis card bill due in 3 days")
        XCTAssertTrue(d3.body.contains("₹30,200"), d3.body)
        // Same input → same ids (rescheduling replaces, doesn't duplicate).
        XCTAssertEqual(plan, ReminderPlan.plan(cards: [card, soon, paid], upcoming: up, now: now, zone: zone))
        XCTAssertEqual(EpochDay.components(today, hour: 10), DateComponents(year: 2026, month: 12, day: 25, hour: 10, minute: 0))
    }

    func testEpochDay() {
        XCTAssertEqual(EpochDay.of(year: 1970, month: 1, day: 1), 0)
        XCTAssertEqual(EpochDay.of(year: 2026, month: 8, day: 30), 20695)
        for d: Int64 in [0, 20695, 20819, 21000, 11016] {
            let c = EpochDay.civil(d)
            XCTAssertEqual(EpochDay.of(year: c.year, month: c.month, day: c.day), d)
        }
        XCTAssertNil(EpochDay.validated(year: 2027, month: 2, day: 30))
        XCTAssertEqual(EpochDay.from(ms: now, zone: zone), today)
    }
}
