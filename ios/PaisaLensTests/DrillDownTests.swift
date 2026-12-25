import XCTest
@testable import PaisaLens

/// docs/specs/drill-down.md: the filter each summary emits lists exactly the transactions behind
/// the number, and its total equals the number.
final class DrillDownTests: XCTestCase {
    let zone = TimeZone(identifier: "Asia/Kolkata")!
    let end = YearMonth(2026, 12)
    var nextId: Int64 = 0
    private var cal: Calendar { TxnFilter.calendar(zone) }

    private func ms(_ m: YearMonth, _ day: Int, _ hour: Int, _ minute: Int = 0) -> Int64 {
        Clock.ms(cal.date(from: DateComponents(year: m.year, month: m.month, day: day, hour: hour, minute: minute))!)
    }

    private func t(_ ts: Int64, _ paise: Int64, _ cat: PaisaLens.Category, _ merchant: String, _ dir: Direction = .DEBIT,
                   kind: Kind = .PAYMENT, channel: Channel = .UPI, timeKnown: Bool = true, excluded: Bool = false, acct: String? = "1234") -> TxnView {
        nextId += 1
        return TxnView(id: nextId, amountPaise: paise, direction: dir, kind: kind, category: cat, merchant: merchant, timestamp: ts,
                       channel: channel, timeKnown: timeKnown, excluded: excluded, accountLast4: acct)
    }

    /// Six months with the awkward cases: excluded, failed, a self-transfer, refunds (one month
    /// with more refunds than spending), unknown times, 04:xx and 23:xx, two spellings of a
    /// merchant, a row exactly on a month boundary.
    private func data() -> [TxnView] {
        var out: [TxnView] = []
        for i in 0..<6 {
            let m = end.minus(5 - i)
            out.append(t(ms(m, 1, 10), 80_000_00, .INCOME, "ACME PVT LTD", .CREDIT, channel: .NETBANKING))
            out.append(t(ms(m, 2, 9), 20_000_00, .RENT, "Landlord"))
            out.append(t(ms(m, 3, 7), 649_00, .ENTERTAINMENT, "NETFLIX", channel: .CARD, acct: "5566"))
            for d in 4...16 { out.append(t(ms(m, d, 17), 20_00, .FOOD, "Chai Point")) }
            out.append(t(ms(m, 5, 23, 30), Int64(400_00 + i * 10_00), .FOOD, i % 2 == 0 ? "SWIGGY" : "Swiggy Ltd"))
            out.append(t(ms(m, 6, 4, 15), 300_00, .FOOD, "Swiggy"))
            out.append(t(ms(m, 7, 22), Int64(2_000_00 + i * 1_500_00), .SHOPPING, "Amazon", channel: .CARD, acct: "5566"))
            out.append(t(ms(m, 8, 12), 1_234_00, .SHOPPING, "Statement row", timeKnown: false))
            out.append(t(ms(m, 9, 13), 999_00, .SHOPPING, "Myntra", kind: .FAILED))
            out.append(t(ms(m, 10, 14), 5_000_00, .SHOPPING, "Hidden", excluded: true))
            out.append(t(ms(m, 11, 9), 10_000_00, .TRANSFER, "Own savings"))
            out.append(t(ms(m, 12, 15), 150_00, .REFUND, "Amazon", .CREDIT, kind: .REFUND))
            out.append(t(ms(m, 13, 18), 777_00, .OTHER, "Unknown"))
        }
        // Exactly on the November → December boundary: December.
        out.append(t(end.startMs(zone), 555_00, .GROCERIES, "Zepto"))
        // October: refunds bigger than spending is impossible here, so a separate quiet month before.
        let quiet = end.minus(6)
        out.append(t(ms(quiet, 3, 10), 100_00, .FOOD, "Swiggy"))
        out.append(t(ms(quiet, 4, 10), 900_00, .REFUND, "Swiggy", .CREDIT, kind: .REFUND))
        return out
    }

    private func total(_ f: TxnFilter, _ v: [TxnView]) -> DrillTotal { f.total(f.apply(v, zone: zone)) }

    // MARK: TxnFilter

    func testFilterFields() {
        let v = data()
        let ins = Insights(zone: zone)
        let dec = TxnFilter.month(end, zone: zone, basis: .all, title: "")
        XCTAssertEqual(dec.apply(v, zone: zone).count, v.filter { ins.monthOf($0.timestamp) == end }.count)
        XCTAssertTrue(dec.apply(v, zone: zone).contains { $0.timestamp == end.startMs(zone) }, "from is inclusive")
        XCTAssertFalse(TxnFilter.month(end.minus(1), zone: zone, basis: .all, title: "").apply(v, zone: zone).contains { $0.timestamp == end.startMs(zone) }, "to is exclusive")

        XCTAssertTrue(TxnFilter(direction: .CREDIT).apply(v, zone: zone).allSatisfy { $0.direction == .CREDIT })
        XCTAssertEqual(Set(TxnFilter(kinds: [.FAILED, .REFUND]).apply(v, zone: zone).map(\.kind)), [.FAILED, .REFUND])
        XCTAssertTrue(TxnFilter(category: .RENT).apply(v, zone: zone).allSatisfy { $0.category == .RENT })
        XCTAssertEqual(TxnFilter(accountLast4: "5566").apply(v, zone: zone).count, 12)
        XCTAssertEqual(TxnFilter(ids: [1, 2, 999]).apply(v, zone: zone).map(\.id), [2, 1], "ids, newest first")

        // Merchant key joins spellings; "Unknown" never matches.
        let sw = TxnFilter(merchantKey: "swiggy").apply(v, zone: zone)
        XCTAssertEqual(Set(sw.map(\.merchant)), ["SWIGGY", "Swiggy Ltd", "Swiggy"])
        XCTAssertTrue(TxnFilter(merchantKey: Similarity.key("Unknown")).apply(v, zone: zone).isEmpty)

        // Weekday: ISO Monday = 1.
        for d in Weekday.allCases {
            XCTAssertTrue(TxnFilter(weekday: d.rawValue).apply(v, zone: zone).allSatisfy { ins.weekday($0.timestamp) == d })
        }
        XCTAssertEqual(TxnFilter(weekday: 7).apply(v, zone: zone).count, v.filter { ins.weekday($0.timestamp) == .SUN }.count)

        // Hours: [from, to), wrap past midnight, unknown time never matches.
        let late = TxnFilter(hourFrom: 22, hourTo: 4).apply(v, zone: zone)
        XCTAssertTrue(late.allSatisfy { let h = ins.hour($0.timestamp); return (h >= 22 || h < 4) && $0.timeKnown })
        XCTAssertTrue(late.contains { ins.hour($0.timestamp) == 23 })
        XCTAssertFalse(late.contains { ins.hour($0.timestamp) == 4 }, "04:15 is outside 22..4")
        XCTAssertTrue(TxnFilter(hourFrom: 4, hourTo: 5).apply(v, zone: zone).allSatisfy { ins.hour($0.timestamp) == 4 })
        XCTAssertFalse(TxnFilter(hourFrom: 23, hourTo: 24).apply(v, zone: zone).isEmpty)
        XCTAssertFalse(TxnFilter(hourFrom: 0, hourTo: 24).apply(v, zone: zone).contains { !$0.timeKnown })

        // Combined.
        var f = TxnFilter.month(end, zone: zone, basis: .spend, title: "")
        f.category = .FOOD; f.hourFrom = 22; f.hourTo = 5; f.merchantKey = "swiggy"
        let both = f.apply(v, zone: zone)
        XCTAssertEqual(both.count, 2)
        XCTAssertTrue(both.allSatisfy { $0.isSpend && ins.monthOf($0.timestamp) == end })
    }

    func testBasisAndTotals() {
        let v = data()
        let all = TxnFilter().apply(v, zone: zone)
        XCTAssertEqual(all.count, v.count, ".all keeps excluded and failed rows")
        XCTAssertTrue(TxnFilter(basis: .counted).apply(v, zone: zone).allSatisfy(\.counts))
        XCTAssertFalse(TxnFilter(basis: .spend).apply(v, zone: zone).contains { $0.category == .TRANSFER || $0.excluded || $0.kind == .FAILED })
        // Refunds above spending: net spending is 0, like netSpentPaise.
        let quiet = Insights(zone: zone).summary(v, end.minus(6))
        XCTAssertEqual(quiet.netSpentPaise, 0)
        XCTAssertEqual(total(quiet.spentFilter, v).paise, 0)
        // Card spends only: "Paid out", positive.
        let out = total(TxnFilter(direction: .DEBIT, kinds: [.PAYMENT], accountLast4: "5566", basis: .counted), v)
        XCTAssertEqual(out.label, "Paid out")
        XCTAssertGreaterThan(out.paise, 0)
        let acct = v.filter { $0.accountLast4 == "1234" && $0.counts }
        let net = acct.reduce(Int64(0)) { $0 + ($1.direction == .CREDIT ? $1.amountPaise : -$1.amountPaise) }
        let a = total(TxnFilter(accountLast4: "1234"), v)
        XCTAssertEqual(a.label, "Money in − money out")
        XCTAssertEqual(a.paise, net, "excluded and failed rows listed but not added")
        XCTAssertEqual(TxnFilter(accountLast4: "1234").apply(v, zone: zone).count, v.filter { $0.accountLast4 == "1234" }.count)
        // Narrowed keeps the basis.
        let n = quiet.spentFilter.narrowed(to: [1, 2], title: "x")
        XCTAssertEqual(n.basis, .netSpend)
        XCTAssertEqual(n.ids, [1, 2])
    }

    // MARK: Home / month summaries

    private func assertMonth(_ v: [TxnView], _ m: YearMonth, budgets: [String: Int64] = [:], file: StaticString = #filePath, line: UInt = #line) {
        let ins = Insights(zone: zone)
        let s = ins.summary(v, m)
        XCTAssertEqual(total(s.spentFilter, v).paise, s.netSpentPaise, "hero \(m)", file: file, line: line)
        XCTAssertEqual(total(s.incomeFilter, v).paise, s.incomePaise, "income \(m)", file: file, line: line)
        XCTAssertEqual(total(s.refundsFilter, v).paise, s.refundsPaise, "refunds \(m)", file: file, line: line)
        XCTAssertEqual(total(s.countedFilter, v).count, s.txnCount, "txn count \(m)", file: file, line: line)
        for (c, amt) in s.byCategory { XCTAssertEqual(total(s.categoryFilter(c), v).paise, amt, "\(c) \(m)", file: file, line: line) }
        for (name, amt) in s.topMerchants { XCTAssertEqual(total(s.merchantFilter(name), v).paise, amt, "\(name) \(m)", file: file, line: line) }
        for (ch, amt) in s.byChannel { XCTAssertEqual(total(s.channelFilter(ch), v).paise, amt, "\(ch) \(m)", file: file, line: line) }
        for b in BudgetStatus.compute(budgets: budgets, summary: s) {
            XCTAssertEqual(total(b.filter, v).paise, b.spentPaise, "budget \(b.key) \(m)", file: file, line: line)
        }
        let inMonth = v.filter { ins.monthOf($0.timestamp) == m }
        let wd = ins.byWeekday(inMonth)
        for d in Weekday.allCases { XCTAssertEqual(total(ins.weekdayFilter(m, d), v).paise, wd[d] ?? 0, "\(d) \(m)", file: file, line: line) }
        let hours = ins.byHour(inMonth)
        for p in DayPart.allCases { XCTAssertEqual(total(ins.dayPartFilter(m, p), v).paise, p.total(hours), "\(p) \(m)", file: file, line: line) }
        XCTAssertEqual(DayPart.allCases.reduce(Int64(0)) { $0 + $1.total(hours) }, hours.values.reduce(0, +), "day parts cover every hour once")
    }

    func testMonthSummaryTotals() {
        let v = data()
        let budgets: [String: Int64] = ["ALL": 50_000_00, "FOOD": 1_000_00, "SHOPPING": 5_000_00, "HEALTH": 1_000_00]
        for i in 0...6 { assertMonth(v, end.minus(i), budgets: budgets) }
        let ins = Insights(zone: zone)
        for (m, amt) in ins.trend(v, end: end) { XCTAssertEqual(total(ins.summary(v, m).spentFilter, v).paise, amt, "trend \(m)") }
        // A zero-spend category budget still drills (to nothing).
        let h = BudgetStatus.compute(budgets: budgets, summary: ins.summary(v, end)).first { $0.key == "HEALTH" }!
        XCTAssertEqual(h.filter.category, .HEALTH)
        XCTAssertTrue(h.filter.apply(v, zone: zone).isEmpty)
    }

    func testInsightsCarryMatchingFilters() {
        var v = data()
        // Make December stand out: shopping spike, more late-night, weekend.
        v.append(t(ms(end, 19, 23), 9_000_00, .SHOPPING, "Flipkart"))
        v.append(t(ms(end, 20, 1), 3_000_00, .FOOD, "Swiggy"))
        let ins = Insights(zone: zone)
        let s = ins.summary(v, end)
        let notes = ins.insights(v, now: end)
        XCTAssertGreaterThanOrEqual(notes.count, 4)
        for n in notes { XCTAssertFalse(n.filter.apply(v, zone: zone).isEmpty, n.title) }
        let top = notes.first { $0.title.hasPrefix("Top merchant") }!
        XCTAssertEqual(total(top.filter, v).paise, s.topMerchants[0].1)
        let late = notes.first { $0.title.hasPrefix("Late-night") }!
        let lateSum = ins.byHour(v.filter { ins.monthOf($0.timestamp) == end }).filter { $0.key >= 22 || $0.key < 4 }.values.reduce(0, +)
        XCTAssertEqual(total(late.filter, v).paise, lateSum)
        XCTAssertTrue(late.title.contains(Amounts.format(lateSum)))
        if let spike = notes.first(where: { $0.title.contains("above usual") }) {
            XCTAssertEqual(total(spike.filter, v).paise, s.byCategory.first { $0.0 == spike.filter.category }!.1)
        } else { XCTFail("expected a category spike") }
        if let up = notes.first(where: { $0.title.hasPrefix("Spending") }) { XCTAssertEqual(total(up.filter, v).paise, s.netSpentPaise) }
        let subs = notes.first { $0.emoji == "🔁" }!
        XCTAssertEqual(Set(subs.filter.apply(v, zone: zone).map(\.id)), Set(ins.recurring(v).flatMap(\.ids)))
    }

    func testRecurringAndUpcomingHistory() {
        let v = data()
        let rec = Insights(zone: zone).recurring(v)
        XCTAssertTrue(rec.contains { $0.merchant == "NETFLIX" })
        for r in rec {
            let list = Insights.recurringFilter(r).apply(v, zone: zone)
            XCTAssertTrue(Set(list.map(\.id)).isSuperset(of: r.ids), r.merchant)
            XCTAssertTrue(list.allSatisfy { $0.isSpend && Similarity.key($0.merchant) == Similarity.key(r.merchant) })
        }
        let now = ms(end, 20, 12)
        let items = Upcoming.items(recurring: rec, txns: v, cards: [], now: now, zone: zone)
        let netflix = items.first { $0.title == "NETFLIX" }!
        XCTAssertEqual(netflix.history.apply(v, zone: zone).count, 6)
    }

    // MARK: Patterns

    private func assertPatterns(_ v: [TxnView], months: Int?, partial: Bool) {
        let o = Patterns(zone: zone).overview(v, end: end, months: months, endIsPartial: partial)
        let label = "months \(String(describing: months)) partial \(partial)"
        for (m, amt) in o.monthly { XCTAssertEqual(total(o.monthFilter(m), v).paise, amt, "month \(m) \(label)") }
        XCTAssertEqual(total(o.spentFilter, v).paise, o.totalSpentPaise, label)
        let full = o.monthsCovered - (partial && o.monthsCovered > 1 ? 1 : 0)
        let spent = total(o.avgSpendFilter, v).paise, income = total(o.avgIncomeFilter, v).paise
        XCTAssertEqual(spent / Int64(full) / 100 * 100, o.avgMonthlySpendPaise, "spend/month \(label)")
        XCTAssertEqual(income / Int64(full) / 100 * 100, o.avgMonthlyIncomePaise, "income/month \(label)")
        XCTAssertEqual(total(o.savedFilter, v).paise, income - spent, label)
        if let r = o.savingsRatePct { XCTAssertEqual(Int((income - spent) * 100 / income), r, label) }
        for c in o.categories {
            XCTAssertEqual(total(o.categoryFilter(c.category), v).paise, c.totalPaise, "\(c.category) \(label)")
            XCTAssertFalse(o.categoryTrendFilter(c).apply(v, zone: zone).isEmpty)
        }
        for m in o.merchants {
            let d = total(o.merchantFilter(m), v)
            XCTAssertEqual(d.paise, m.totalPaise, "\(m.merchant) \(label)")
            XCTAssertEqual(d.count, m.count, "\(m.merchant) \(label)")
        }
        let small = total(o.smallFilter, v)
        XCTAssertEqual(small.paise, o.smallTotalPaise, label); XCTAssertEqual(small.count, o.smallCount, label)
        let spends = o.paymentsFilter.apply(v, zone: zone)
        XCTAssertEqual(spends.isEmpty ? 0 : total(o.paymentsFilter, v).paise / Int64(spends.count) / 100 * 100, o.avgPaymentPaise, label)
        XCTAssertEqual(Set(o.biggestFilter.apply(v, zone: zone).map(\.id)), Set(o.biggest.map(\.id)))
        if let d = o.topWeekday {
            let days = Weekday.allCases.map { (d: $0, p: total(o.weekdayFilter($0), v).paise) }
            XCTAssertEqual(days.max { $0.p < $1.p }!.p, days.first { $0.d == d }!.p, "biggest day \(label)")
        }
        if let h = o.peakHour {
            let counts = (0..<24).map { total(o.hourFilter($0), v).count }
            XCTAssertEqual(counts.max(), counts[h], "busiest hour \(label)")
        }
        let timed = (0..<24).reduce(Int64(0)) { $0 + total(o.hourFilter($1), v).paise }
        if o.lateNightPct > 0 { XCTAssertEqual(Int(total(o.lateFilter, v).paise * 100 / timed), o.lateNightPct, label) }
        if let r = o.weekendDayVsWeekday {
            let we = Double(total(o.weekendFilter, v).paise)
            let wd = Double(total(o.paymentsFilter, v).paise) - we
            XCTAssertEqual(r, (we / 2) / (wd / 5), accuracy: 0.0001, label)
        }
        if o.recurringCount > 0 { XCTAssertFalse(o.recurringFilter.apply(v, zone: zone).isEmpty) }
        for h in o.highlights { XCTAssertFalse(h.filter.apply(v, zone: zone).isEmpty, h.title) }
    }

    func testPatternsTotals() {
        let v = data()
        for months in [3, 6, 12, nil] as [Int?] {
            for partial in [false, true] { assertPatterns(v, months: months, partial: partial) }
        }
    }

    func testChartPick() {
        let labels = ["Jul", "Aug", "Sep"]
        XCTAssertEqual(ChartPick.index(labels, "Aug"), 1)
        XCTAssertNil(ChartPick.index(labels, "Dec"))
    }

    // MARK: Demo data through the repository (cards, balances, edits)

    @MainActor
    func testDemoDataDrillDowns() throws {
        let repo = try Repository(store: nil)
        DemoData.seed(repo)
        func check(_ step: String) {
            let v = repo.views
            let ins = Insights()
            let now = YearMonth.now()
            for i in 0...6 {
                let m = now.minus(i), s = ins.summary(v, m)
                XCTAssertEqual(s.spentFilter.total(s.spentFilter.apply(v)).paise, s.netSpentPaise, "\(step) hero \(m)")
                XCTAssertEqual(s.incomeFilter.total(s.incomeFilter.apply(v)).paise, s.incomePaise, step)
                XCTAssertEqual(s.refundsFilter.total(s.refundsFilter.apply(v)).paise, s.refundsPaise, step)
                for (c, amt) in s.byCategory { XCTAssertEqual(s.categoryFilter(c).total(s.categoryFilter(c).apply(v)).paise, amt, "\(step) \(c)") }
                for (n, amt) in s.topMerchants { XCTAssertEqual(s.merchantFilter(n).total(s.merchantFilter(n).apply(v)).paise, amt, "\(step) \(n)") }
            }
            let notes = ins.insights(v, now: now)
            XCTAssertFalse(notes.isEmpty)
            for n in notes { XCTAssertFalse(n.filter.apply(v).isEmpty, "\(step) \(n.title)") }
            let o = Patterns().overview(v, end: now, months: 6)
            for c in o.categories { XCTAssertEqual(o.categoryFilter(c.category).total(o.categoryFilter(c.category).apply(v)).paise, c.totalPaise, step) }
            for m in o.merchants { XCTAssertEqual(o.merchantFilter(m).total(o.merchantFilter(m).apply(v)).paise, m.totalPaise, step) }
            for h in o.highlights { XCTAssertFalse(h.filter.apply(v).isEmpty, "\(step) \(h.title)") }

            let cards = Cards.summaries(events: repo.allCardEvents, txns: Array(repo.txns.values), now: Clock.nowMs())
            XCTAssertFalse(cards.isEmpty)
            for c in cards {
                XCTAssertEqual(c.cycleFilter.total(c.cycleFilter.apply(v)).paise, c.cycleSpendPaise, "\(step) cycle \(c.last4)")
                XCTAssertEqual(c.paidFilter.total(c.paidFilter.apply(v)).paise, c.paidPaise, "\(step) paid \(c.last4)")
            }
            XCTAssertTrue(cards.contains { $0.cycleSpendPaise > 0 && $0.paidPaise > 0 })
            let bal = Balances.compute(records: repo.records.values.map(\.p), cardLast4s: Set(repo.cardEvents.values.map(\.cardLast4)), now: Clock.nowMs())
            XCTAssertFalse(bal.accounts.isEmpty)
            for a in bal.accounts { XCTAssertFalse(a.filter.apply(v).isEmpty, "\(step) account \(a.last4)") }
            let up = Upcoming.items(recurring: ins.recurring(v), txns: v, cards: cards, now: Clock.nowMs())
            XCTAssertTrue(up.contains { !$0.isCardBill })
            for u in up { XCTAssertFalse(u.history.apply(v).isEmpty, "\(step) upcoming \(u.title)") }
        }
        check("seeded")
        // Edits from the detail screen keep drill-downs and summaries in step.
        let s = Insights().summary(repo.views, YearMonth.now())
        let target = s.spentFilter.apply(repo.views).first { $0.isSpend }!
        repo.setExcluded(target.id, true); check("excluded")
        repo.setExcluded(target.id, false)
        repo.setCategory(target.id, .HEALTH, applyToMerchant: false); check("recategorised")
        let d = try XCTUnwrap(repo.deleteTxns([target.id])); check("deleted")
        XCTAssertTrue(repo.undoDelete(d)); check("undone")
    }
}
