import Foundation

/// The read-only view of a transaction used for analysis.
struct TxnView: Equatable {
    let id: Int64
    let amountPaise: Int64
    let direction: Direction
    let kind: Kind
    let category: Category
    let merchant: String
    let timestamp: Int64
    var channel: Channel = .OTHER
    /// False for statement-only or pasted rows, whose time of day is unknown.
    var timeKnown: Bool = true
    var excluded: Bool = false
    var accountLast4: String? = nil
    /// On an account marked "Not mine": listed under it, never counted (docs/specs/my-accounts.md §5.5).
    var notMine: Bool = false
    /// Display name of the account it was paid from (root of a linked card), when known.
    var accountName: String? = nil

    var counts: Bool { !excluded && !notMine && kind != .FAILED }

    /// How summaries treat this row, with the reason when it is in no total.
    enum Counting: Equatable {
        case spending, income, refund
        case failed, notMine, excluded
        /// Counted, but its category is neither spending, income nor a refund (transfer, card bill, …).
        case outside(Category)
    }
    var counting: Counting {
        // Failed first: "Mark as failed" also excludes.
        if kind == .FAILED { return .failed }
        if notMine { return .notMine }
        if excluded { return .excluded }
        if isSpend { return .spending }
        if isRefund { return .refund }
        if isIncome { return .income }
        return .outside(category)
    }
    var isSpend: Bool { counts && direction == .DEBIT && category.isSpending }
    var isRefund: Bool { counts && direction == .CREDIT && category == .REFUND }
    var isIncome: Bool { counts && direction == .CREDIT && category == .INCOME }
}

struct MonthSummary {
    let month: YearMonth
    let spentPaise: Int64
    let refundsPaise: Int64
    let incomePaise: Int64
    let byCategory: [(Category, Int64)]
    let topMerchants: [(String, Int64)]
    let byChannel: [(Channel, Int64)]
    let txnCount: Int
    var netSpentPaise: Int64 { max(spentPaise - refundsPaise, 0) }
    var zone: TimeZone = .current
    /// The month's spending rows (for exact-name merchant and channel drill-downs).
    var spends: [TxnView] = []
    /// "How you paid": by account display name (a linked card under its account); rows without an
    /// account by channel.
    var byAccount: [(String, Int64)] = []

    // Drill-down filters for each number this summary shows (docs/specs/drill-down.md).
    private func f(_ basis: TxnBasis, _ title: String) -> TxnFilter { TxnFilter.month(month, zone: zone, basis: basis, title: title) }
    /// `netSpentPaise`: the hero, trend bars and the overall budget.
    var spentFilter: TxnFilter { f(.netSpend, "Spending") }
    var incomeFilter: TxnFilter { f(.income, "Income") }
    var refundsFilter: TxnFilter { f(.refunds, "Refunds") }
    /// `txnCount`.
    var countedFilter: TxnFilter { f(.counted, "All transactions") }
    func categoryFilter(_ c: Category) -> TxnFilter {
        var x = f(.spend, "\(c.emoji) \(c.label)"); x.category = c; return x
    }
    /// `topMerchants` groups by exact name, so the ids of that name's spends.
    func merchantFilter(_ name: String) -> TxnFilter {
        var x = f(.spend, name); x.ids = Set(spends.filter { $0.merchant == name }.map(\.id)); return x
    }
    func channelFilter(_ ch: Channel) -> TxnFilter {
        var x = f(.spend, "Paid by \(ch.label)"); x.ids = Set(spends.filter { $0.channel == ch }.map(\.id)); return x
    }
    /// A `byAccount` row.
    func accountFilter(_ name: String) -> TxnFilter {
        var x = f(.spend, "Paid from \(name)"); x.ids = Set(spends.filter { Self.payKey($0) == name }.map(\.id)); return x
    }
    static func payKey(_ t: TxnView) -> String { t.accountName ?? t.channel.label }
}

struct Recurring: Equatable, Identifiable {
    let merchant: String
    let typicalPaise: Int64
    let intervalDays: Int
    let occurrences: Int
    let lastTimestamp: Int64
    let nextExpected: Int64
    /// The payments that made it regular (within 10% of the typical amount).
    var ids: [Int64] = []
    var id: String { merchant }
}

struct Insight: Equatable, Identifiable {
    let emoji: String
    let title: String
    let detail: String
    /// The transactions behind it: every insight carries one.
    let filter: TxnFilter
    var id: String { title }
}

/// ISO weekday, Monday = 1 ... Sunday = 7 (java.time.DayOfWeek order).
enum Weekday: Int, CaseIterable { case MON = 1, TUE, WED, THU, FRI, SAT, SUN
    var short: String { ["Mo", "Tu", "We", "Th", "Fr", "Sa", "Su"][rawValue - 1] }
    var name: String { ["Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday"][rawValue - 1] }
}

struct Insights {
    let zone: TimeZone
    init(zone: TimeZone = .current) { self.zone = zone }

    private var cal: Calendar { var c = Calendar(identifier: .gregorian); c.timeZone = zone; return c }

    func monthOf(_ ts: Int64) -> YearMonth { YearMonth.of(ts, zone) }

    private static func sumDesc<K: Hashable>(_ list: [TxnView], _ key: (TxnView) -> K) -> [(K, Int64)] {
        // Stable sort keeps first-seen order for ties, like Kotlin's sortedByDescending.
        let groups = list.orderedGroups(by: key).map { ($0.0, $0.1.reduce(Int64(0)) { $0 + $1.amountPaise }) }
        return groups.enumerated().sorted { a, b in a.element.1 != b.element.1 ? a.element.1 > b.element.1 : a.offset < b.offset }.map(\.element)
    }

    func summary(_ txns: [TxnView], _ month: YearMonth) -> MonthSummary {
        let inMonth = txns.filter { monthOf($0.timestamp) == month }
        let spends = inMonth.filter(\.isSpend)
        return MonthSummary(
            month: month,
            spentPaise: spends.reduce(0) { $0 + $1.amountPaise },
            refundsPaise: inMonth.filter(\.isRefund).reduce(0) { $0 + $1.amountPaise },
            incomePaise: inMonth.filter(\.isIncome).reduce(0) { $0 + $1.amountPaise },
            byCategory: Self.sumDesc(spends) { $0.category },
            topMerchants: Array(Self.sumDesc(spends) { $0.merchant }.prefix(10)),
            byChannel: Self.sumDesc(spends) { $0.channel },
            txnCount: inMonth.filter(\.counts).count,
            zone: zone, spends: spends,
            byAccount: Self.sumDesc(spends) { MonthSummary.payKey($0) }
        )
    }

    /// Net spending for each of the last `months` months ending at `end`, oldest first.
    func trend(_ txns: [TxnView], end: YearMonth, months: Int = 6) -> [(YearMonth, Int64)] {
        stride(from: months - 1, through: 0, by: -1).map { end.minus($0) }.map { ($0, summary(txns, $0).netSpentPaise) }
    }

    func weekday(_ ts: Int64) -> Weekday {
        let w = cal.component(.weekday, from: Clock.date(ts)) // 1 = Sunday
        return Weekday(rawValue: w == 1 ? 7 : w - 1)!
    }

    func hour(_ ts: Int64) -> Int { cal.component(.hour, from: Clock.date(ts)) }

    /// `byWeekday` of one month.
    func weekdayFilter(_ month: YearMonth, _ d: Weekday) -> TxnFilter {
        var x = TxnFilter.month(month, zone: zone, basis: .spend, title: "\(d.name)s"); x.weekday = d.rawValue; return x
    }

    /// `byHour` of one month, over the hours of `part`.
    func dayPartFilter(_ month: YearMonth, _ part: DayPart) -> TxnFilter {
        hourFilter(month, part.hours.from, part.hours.to, title: part.rawValue)
    }

    func hourFilter(_ month: YearMonth, _ from: Int, _ to: Int, title: String) -> TxnFilter {
        var x = TxnFilter.month(month, zone: zone, basis: .spend, title: title); x.hourFrom = from; x.hourTo = to; return x
    }

    /// A regular payment's history: every spend at that merchant, all time.
    static func recurringFilter(_ r: Recurring) -> TxnFilter {
        TxnFilter(merchantKey: Similarity.key(r.merchant), title: r.merchant, subtitle: "All payments", basis: .spend)
    }

    /// The payments behind a set of regular payments ("N regular payments found", fixed commitments).
    static func recurringIdsFilter(_ subs: [Recurring], title: String, subtitle: String = "Regular payments, all time") -> TxnFilter {
        TxnFilter(ids: Set(subs.flatMap(\.ids)), title: title, subtitle: subtitle, basis: .spend)
    }

    func byWeekday(_ txns: [TxnView]) -> [Weekday: Int64] {
        var out: [Weekday: Int64] = [:]
        for t in txns where t.isSpend { out[weekday(t.timestamp), default: 0] += t.amountPaise }
        return out
    }

    /// Spending by hour of day; rows with unknown time are left out.
    func byHour(_ txns: [TxnView]) -> [Int: Int64] {
        var out: [Int: Int64] = [:]
        for t in txns where t.isSpend && t.timeKnown { out[hour(t.timestamp), default: 0] += t.amountPaise }
        return out
    }

    /// Subscriptions and other regular payments: same merchant, similar amount, steady interval.
    func recurring(_ txns: [TxnView]) -> [Recurring] {
        var out: [Recurring] = []
        for (_, list) in txns.filter({ $0.isSpend && $0.merchant != "Unknown" }).orderedGroups(by: { Similarity.key($0.merchant) }) {
            let sorted = list.enumerated().sorted { a, b in a.element.timestamp != b.element.timestamp ? a.element.timestamp < b.element.timestamp : a.offset < b.offset }.map(\.element)
            if sorted.count < 2 { continue }
            let median = sorted.map(\.amountPaise).sorted()[sorted.count / 2]
            let similar = sorted.filter { abs($0.amountPaise - median) <= median / 10 }
            if similar.count < 2 { continue }
            let gaps = zip(similar, similar.dropFirst()).map { Double($1.timestamp - $0.timestamp) / 86_400_000.0 }
            // Median gap: one late or skipped payment shouldn't hide a subscription.
            let medianGap = gaps.sorted()[gaps.count / 2]
            let period = [7.0, 14.0, 30.0, 91.0, 365.0].min { abs($0 - medianGap) < abs($1 - medianGap) }!
            let tolerance = period <= 14 ? 1.5 : period * 0.2
            let onBeat = gaps.filter { abs($0 - period) <= tolerance }.count
            // Short periods need more evidence and near-identical amounts (food orders are not subscriptions).
            let enough: Bool
            if period <= 14 { enough = similar.count >= 4 && similar.allSatisfy { abs($0.amountPaise - median) <= median / 50 } }
            else if period <= 30 { enough = similar.count >= 3 || (similar.count == 2 && onBeat == 1) }
            else { enough = similar.count >= 2 }
            if enough && onBeat * 10 >= gaps.count * 7 {
                let last = similar.last!
                out.append(Recurring(merchant: last.merchant, typicalPaise: median, intervalDays: Int(period.rounded()),
                                     occurrences: similar.count, lastTimestamp: last.timestamp,
                                     nextExpected: last.timestamp + Int64(period * 86_400_000), ids: similar.map(\.id)))
            }
        }
        return out.enumerated().sorted { a, b in a.element.typicalPaise != b.element.typicalPaise ? a.element.typicalPaise > b.element.typicalPaise : a.offset < b.offset }.map(\.element)
    }

    /// Late night: 10 pm to 4 am.
    static let LATE = (from: 22, to: 4)

    func lateNightFilter(_ month: YearMonth) -> TxnFilter { hourFilter(month, Self.LATE.from, Self.LATE.to, title: "Late night (10 pm – 4 am)") }

    /// `byWeekday` Saturday + Sunday of `list`, as ids.
    func weekendFilter(_ list: [TxnView], _ month: YearMonth) -> TxnFilter {
        var x = TxnFilter.month(month, zone: zone, basis: .spend, title: "Weekends")
        x.ids = Set(list.filter { $0.isSpend && [.SAT, .SUN].contains(weekday($0.timestamp)) }.map(\.id))
        return x
    }

    /// Plain-language observations for the dashboard.
    func insights(_ txns: [TxnView], now: YearMonth) -> [Insight] {
        var out: [Insight] = []
        let cur = summary(txns, now)
        let prev = summary(txns, now.minus(1))
        if prev.netSpentPaise > 0 && cur.netSpentPaise > 0 {
            let pct = Int((Double(cur.netSpentPaise - prev.netSpentPaise) * 100.0 / Double(prev.netSpentPaise)).rounded())
            if abs(pct) >= 10 {
                out.append(Insight(emoji: pct > 0 ? "📈" : "📉", title: "Spending \(pct > 0 ? "up" : "down") \(abs(pct))% vs last month",
                                   detail: "\(Amounts.format(cur.netSpentPaise)) so far this month, \(Amounts.format(prev.netSpentPaise)) last month.",
                                   filter: cur.spentFilter))
            }
        }
        // Category spikes against the average of the previous three months.
        let history = (1...3).map { summary(txns, now.minus($0)) }.filter { $0.spentPaise > 0 }
        if history.count >= 2 {
            for (cat, amt) in cur.byCategory {
                let avg = history.map { h in Double(h.byCategory.first(where: { $0.0 == cat })?.1 ?? 0) }.reduce(0, +) / Double(history.count)
                if avg > 0 && Double(amt) >= avg * 1.5 && Double(amt) - avg >= 500_00 {
                    out.append(Insight(emoji: cat.emoji, title: "\(cat.label) is \(Int((Double(amt) / avg * 100 - 100).rounded()))% above usual",
                                       detail: "\(Amounts.format(amt)) this month vs about \(Amounts.format(Int64(avg))) a month before.",
                                       filter: cur.categoryFilter(cat)))
                }
            }
        }
        if let (m, amt) = cur.topMerchants.first, cur.spentPaise > 0 {
            out.append(Insight(emoji: "🏪", title: "Top merchant: \(m)", detail: "\(Amounts.format(amt)), \(amt * 100 / cur.spentPaise)% of this month's spending.",
                               filter: cur.merchantFilter(m)))
        }
        let subs = recurring(txns)
        if !subs.isEmpty {
            let monthly = subs.reduce(Int64(0)) { $0 + $1.typicalPaise * 30 / Int64(max($1.intervalDays, 1)) }
            out.append(Insight(emoji: "🔁", title: "\(subs.count) regular payment\(subs.count > 1 ? "s" : "") found",
                               detail: "About \(Amounts.format(monthly / 100 * 100)) a month, e.g. \(subs.prefix(3).map(\.merchant).joined(separator: ", ")).",
                               filter: Self.recurringIdsFilter(subs, title: "Regular payments")))
        }
        let thisMonth = txns.filter { monthOf($0.timestamp) == now }
        let wd = byWeekday(thisMonth)
        let we = (wd[.SAT] ?? 0) + (wd[.SUN] ?? 0)
        let total = wd.values.reduce(0, +)
        if total > 0 && we * 100 / total >= 45 {
            out.append(Insight(emoji: "🎉", title: "Weekends take \(we * 100 / total)% of your spending", detail: "Saturdays and Sundays are only 29% of the days.",
                               filter: weekendFilter(thisMonth, now)))
        }
        let late = byHour(thisMonth).filter { TxnFilter.inHours($0.key, from: Self.LATE.from, to: Self.LATE.to) }.values.reduce(0, +)
        if cur.spentPaise > 0 && late * 100 / cur.spentPaise >= 15 {
            out.append(Insight(emoji: "🌙", title: "Late-night spending: \(Amounts.format(late))",
                               detail: "\(late * 100 / cur.spentPaise)% of this month's spending happened between 10 pm and 4 am.",
                               filter: lateNightFilter(now)))
        }
        return out
    }
}

/// Monthly budget progress. key "ALL" = overall, otherwise a Category raw value.
struct BudgetStatus: Identifiable, Equatable {
    let key: String
    let limitPaise: Int64
    let spentPaise: Int64
    /// The transactions counted against it.
    var filter = TxnFilter()
    var id: String { key }
    var category: Category? { key == "ALL" ? nil : Category(rawValue: key) }
    var fraction: Double { limitPaise > 0 ? Double(spentPaise) / Double(limitPaise) : 0 }
    /// 0 = fine, 80 = warning, 100 = over.
    var level: Int { fraction >= 1 ? 100 : (fraction >= 0.8 ? 80 : 0) }

    static func compute(budgets: [String: Int64], summary: MonthSummary) -> [BudgetStatus] {
        let order = ["ALL"] + Category.allCases.map(\.rawValue)
        return order.compactMap { k in
            guard let limit = budgets[k] else { return nil }
            let spent = k == "ALL" ? summary.netSpentPaise : (summary.byCategory.first { $0.0.rawValue == k }?.1 ?? 0)
            var f = k == "ALL" ? summary.spentFilter : Category(rawValue: k).map(summary.categoryFilter) ?? summary.spentFilter
            f.subtitle = "\(summary.month.label) · budget \(Amounts.format(limit))"
            return BudgetStatus(key: k, limitPaise: limit, spentPaise: spent, filter: f)
        }
    }
}
