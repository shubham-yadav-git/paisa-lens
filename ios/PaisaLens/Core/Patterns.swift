import Foundation

/// Port of Patterns.kt: the overall picture across many months. Averages, where the money goes
/// and how that is changing, habits (small payments, weekends, time of day) and commitments.
struct CategoryShare: Equatable, Identifiable {
    let category: Category; let totalPaise: Int64; let pct: Int; let changePct: Int?
    var id: String { category.rawValue }
}

struct MerchantStat: Equatable, Identifiable {
    let merchant: String; let totalPaise: Int64; let count: Int; let avgPaise: Int64
    var id: String { merchant }
}

struct PatternOverview {
    let from: YearMonth
    let to: YearMonth
    let monthsCovered: Int
    let totalSpentPaise: Int64
    let totalIncomePaise: Int64
    let avgMonthlySpendPaise: Int64
    let avgMonthlyIncomePaise: Int64
    let savingsRatePct: Int?
    let monthly: [(YearMonth, Int64)]
    let highestMonth: (YearMonth, Int64)?
    let lowestMonth: (YearMonth, Int64)?
    let categories: [CategoryShare]
    let merchants: [MerchantStat]
    let paymentsPerMonth: Int
    let avgPaymentPaise: Int64
    let smallCount: Int
    let smallTotalPaise: Int64
    let smallPerMonthPaise: Int64
    let weekendDayVsWeekday: Double?
    let topWeekday: Weekday?
    let peakHour: Int?
    let lateNightPct: Int
    let recurringMonthlyPaise: Int64
    let recurringCount: Int
    let biggest: [TxnView]
    var highlights: [Insight] = []
    var isEmpty: Bool { totalSpentPaise == 0 && totalIncomePaise == 0 }
}

struct Patterns {
    static let SMALL_LIMIT_PAISE: Int64 = 200_00
    static let MIN_TIMED = 10
    let zone: TimeZone
    private let ins: Insights
    init(zone: TimeZone = .current) { self.zone = zone; ins = Insights(zone: zone) }

    private func monthsBetween(_ a: YearMonth, _ b: YearMonth) -> Int { (b.year - a.year) * 12 + (b.month - a.month) }

    /// Overview of the `months` months ending at `end` (nil = since the first transaction).
    /// A running `end` month is charted but left out of averages, lowest month and trends.
    func overview(_ txns: [TxnView], end: YearMonth, months: Int?, endIsPartial: Bool? = nil) -> PatternOverview {
        let partial = endIsPartial ?? (end == YearMonth.now(zone))
        let first = txns.filter(\.counts).map(\.timestamp).min().map(ins.monthOf) ?? end
        let firstClamped = min(first, end)
        let start = months.map { max(end.minus($0 - 1), firstClamped) } ?? firstClamped
        let n = max(monthsBetween(start, end) + 1, 1)
        let inRange = txns.filter { let m = ins.monthOf($0.timestamp); return m >= start && m <= end }
        let spends = inRange.filter(\.isSpend)
        let refunds = inRange.filter(\.isRefund).reduce(0) { $0 + $1.amountPaise }
        let spent = max(spends.reduce(0) { $0 + $1.amountPaise } - refunds, 0)
        let income = inRange.filter(\.isIncome).reduce(0) { $0 + $1.amountPaise }
        let monthly = (0..<n).map { start.plus($0) }.map { ($0, ins.summary(txns, $0).netSpentPaise) }

        let dropLast = partial && n > 1
        let full = dropLast ? n - 1 : n
        let lastFull = dropLast ? end.minus(1) : end
        let fullRange = inRange.filter { !dropLast || ins.monthOf($0.timestamp) != end }
        let fullSpends = fullRange.filter(\.isSpend)
        let fullSpent = max(fullSpends.reduce(0) { $0 + $1.amountPaise } - fullRange.filter(\.isRefund).reduce(0) { $0 + $1.amountPaise }, 0)
        let fullIncome = fullRange.filter(\.isIncome).reduce(0) { $0 + $1.amountPaise }
        let withData = monthly.prefix(full).filter { $0.1 > 0 }

        let gross = max(spends.reduce(0) { $0 + $1.amountPaise }, 1)
        // Ordered groups and stable sorts throughout, so ties resolve like Kotlin's groupBy/sortedBy.
        let byCat = spends.orderedGroups(by: \.category).map { ($0.0, $0.1.reduce(Int64(0)) { $0 + $1.amountPaise }) }
        func catAvg(_ c: Category, from: YearMonth, count: Int) -> Double {
            let total = (0..<count).map { from.plus($0) }.reduce(Int64(0)) { acc, m in
                acc + (ins.summary(txns, m).byCategory.first { $0.0 == c }?.1 ?? 0)
            }
            return Double(total) / Double(count)
        }
        let canTrend = full >= 4
        let recentN = full >= 6 ? 3 : 2
        let categories: [CategoryShare] = Self.stableDesc(byCat) { $0.1 }.map { c, v in
            var change: Int?
            if canTrend {
                let recent = catAvg(c, from: lastFull.minus(recentN - 1), count: recentN)
                let before = catAvg(c, from: lastFull.minus(2 * recentN - 1), count: recentN)
                if before > 0 { change = Self.roundToInt((recent - before) * 100 / before) }
            }
            return CategoryShare(category: c, totalPaise: v, pct: Int(v * 100 / gross), changePct: change)
        }
        let merchantGroups: [MerchantStat] = spends.filter { $0.merchant != "Unknown" }.orderedGroups { Similarity.key($0.merchant) }
            .map { _, list in
                let total = list.reduce(0) { $0 + $1.amountPaise }
                let name = Self.firstMax(list.orderedGroups(by: \.merchant).map { ($0.0, $0.1.count) })!
                return MerchantStat(merchant: name, totalPaise: total, count: list.count, avgPaise: total / Int64(list.count))
            }
        let merchants = Array(Self.stableDesc(merchantGroups) { $0.totalPaise }.prefix(8))

        let small = spends.filter { $0.amountPaise < Self.SMALL_LIMIT_PAISE }
        let smallFull = fullSpends.filter { $0.amountPaise < Self.SMALL_LIMIT_PAISE }.reduce(0) { $0 + $1.amountPaise }
        let byDay = spends.orderedGroups { ins.weekday($0.timestamp) }.map { ($0.0, $0.1.reduce(Int64(0)) { $0 + $1.amountPaise }) }
        let dayTotal = { (d: Weekday) in byDay.first { $0.0 == d }?.1 ?? 0 }
        let weekendTotal = dayTotal(.SAT) + dayTotal(.SUN)
        let weekdayTotal = byDay.reduce(Int64(0)) { $0 + $1.1 } - weekendTotal
        let ratio: Double? = (weekdayTotal > 0 && weekendTotal > 0) ? (Double(weekendTotal) / 2) / (Double(weekdayTotal) / 5) : nil
        let timed = spends.filter(\.timeKnown)
        let hours = ins.byHour(spends)
        let timedTotal = hours.values.reduce(0, +)
        let late = hours.filter { $0.key >= 22 || $0.key < 4 }.values.reduce(0, +)
        let hourCounts = timed.orderedGroups { ins.hour($0.timestamp) }.map { ($0.0, $0.1.count) }
        let recurring = ins.recurring(txns)
        let recurringMonthly = recurring.reduce(Int64(0)) { $0 + $1.typicalPaise * 30 / Int64(max($1.intervalDays, 1)) } / 100 * 100

        var o = PatternOverview(
            from: start, to: end, monthsCovered: n,
            totalSpentPaise: spent, totalIncomePaise: income,
            avgMonthlySpendPaise: fullSpent / Int64(full) / 100 * 100,
            avgMonthlyIncomePaise: fullIncome / Int64(full) / 100 * 100,
            savingsRatePct: fullIncome > 0 ? Int((fullIncome - fullSpent) * 100 / fullIncome) : nil,
            monthly: monthly,
            highestMonth: withData.max { $0.1 < $1.1 },
            lowestMonth: withData.count >= 2 ? withData.min { $0.1 < $1.1 } : nil,
            categories: categories, merchants: merchants,
            paymentsPerMonth: fullSpends.count / full,
            avgPaymentPaise: spends.isEmpty ? 0 : spends.reduce(0) { $0 + $1.amountPaise } / Int64(spends.count) / 100 * 100,
            smallCount: small.count, smallTotalPaise: small.reduce(0) { $0 + $1.amountPaise },
            smallPerMonthPaise: smallFull / Int64(full) / 100 * 100,
            weekendDayVsWeekday: ratio,
            topWeekday: Self.firstMax(byDay),
            // Busiest hour by number of payments: one big rent transfer shouldn't define your day.
            peakHour: timed.count < Self.MIN_TIMED ? nil : Self.firstMax(hourCounts),
            lateNightPct: (timed.count < Self.MIN_TIMED || timedTotal == 0) ? 0 : Int(late * 100 / timedTotal),
            recurringMonthlyPaise: recurringMonthly, recurringCount: recurring.count,
            biggest: Array(Self.stableDesc(spends) { $0.amountPaise }.prefix(5)))
        o.highlights = highlights(o)
        return o
    }

    private func highlights(_ o: PatternOverview) -> [Insight] {
        if o.isEmpty { return [] }
        var out: [Insight] = []
        let per = o.monthsCovered > 1 ? " a month" : ""
        if let s = o.savingsRatePct {
            out.append(Insight(emoji: s >= 20 ? "💪" : (s >= 0 ? "🙂" : "⚠️"),
                               title: s >= 0 ? "You keep \(s)% of what comes in" : "Spending is \(-s)% more than income",
                               detail: "About \(Amounts.format(o.avgMonthlySpendPaise)) out and \(Amounts.format(o.avgMonthlyIncomePaise)) in\(per)."))
        } else {
            out.append(Insight(emoji: "💸", title: "You spend about \(Amounts.format(o.avgMonthlySpendPaise))\(per)", detail: "No income seen yet in this period, so no savings rate."))
        }
        if let c = o.categories.first {
            out.append(Insight(emoji: c.category.emoji, title: "\(c.category.label) is your biggest category", detail: "\(c.pct)% of spending: \(Amounts.format(c.totalPaise))."))
        }
        if let c = o.categories.filter({ $0.changePct != nil && $0.totalPaise >= 1000_00 }).max(by: { abs($0.changePct!) < abs($1.changePct!) }),
           let ch = c.changePct, abs(ch) >= 25 {
            out.append(Insight(emoji: ch > 0 ? "📈" : "📉", title: "\(c.category.label) \(ch > 0 ? "rising" : "falling"): \(ch > 0 ? "+" : "")\(ch)%", detail: "Recent months compared with the months before."))
        }
        if o.smallCount >= 10 && o.smallPerMonthPaise >= 500_00 {
            out.append(Insight(emoji: "☕", title: "Small payments add up to \(Amounts.format(o.smallPerMonthPaise))\(per)", detail: "\(o.smallCount) payments under ₹200 in this period."))
        }
        if let r = o.weekendDayVsWeekday {
            if r >= 1.3 { out.append(Insight(emoji: "🎉", title: "A weekend day costs \(String(format: "%.1f", r))× a weekday", detail: "Weekends are where the money goes.")) }
            else if r <= 0.7 { out.append(Insight(emoji: "💼", title: "Weekdays cost more than weekends", detail: "A weekend day is \(Self.roundToInt(r * 100))% of a weekday.")) }
        }
        if let h = o.peakHour {
            out.append(Insight(emoji: "🕗", title: "Your busiest time to pay: around \(Self.hourLabel(h))",
                               detail: o.lateNightPct >= 15 ? "\(o.lateNightPct)% happens between 10 pm and 4 am." : "From payments with a known time."))
        }
        if o.recurringCount > 0 {
            out.append(Insight(emoji: "🔁", title: "Fixed commitments: \(Amounts.format(o.recurringMonthlyPaise)) a month",
                               detail: "\(o.recurringCount) regular payment\(o.recurringCount > 1 ? "s" : "") (subscriptions, rent, bills)."))
        }
        if let (m, v) = o.highestMonth, o.monthsCovered >= 3 {
            out.append(Insight(emoji: "📅", title: "Most expensive month: \(m.label)", detail: "\(Amounts.format(v)), against an average of \(Amounts.format(o.avgMonthlySpendPaise))."))
        }
        return out
    }

    /// Kotlin's maxBy: the first key with the largest value.
    private static func firstMax<K, V: Comparable>(_ pairs: [(K, V)]) -> K? {
        var best: (K, V)?
        for p in pairs where best == nil || p.1 > best!.1 { best = p }
        return best?.0
    }

    /// Kotlin's sortedByDescending: stable, ties keep their original order.
    private static func stableDesc<T, V: Comparable>(_ list: [T], _ key: (T) -> V) -> [T] {
        list.enumerated().sorted { a, b in key(a.element) != key(b.element) ? key(a.element) > key(b.element) : a.offset < b.offset }.map(\.element)
    }

    /// Kotlin's roundToInt (Math.round): halves round up, also for negatives.
    private static func roundToInt(_ x: Double) -> Int { Int((x + 0.5).rounded(.down)) }

    static func hourLabel(_ h: Int) -> String {
        h == 0 ? "midnight" : h < 12 ? "\(h) am" : h == 12 ? "noon" : "\(h - 12) pm"
    }
}
