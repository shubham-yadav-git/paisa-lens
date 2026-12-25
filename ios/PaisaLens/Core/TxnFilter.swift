import Foundation

/// Which transactions a summary counted and how it added them up. Built on the `TxnView`
/// predicates the summaries use, so the drill-down total follows the same rules as the number.
enum TxnBasis: String, Hashable, Codable {
    /// Everything, excluded and failed rows too; the total uses only counted rows.
    case all
    /// Not excluded and not failed.
    case counted
    /// `isSpend`: counted spending debits. Total = their sum.
    case spend
    /// Spending and refunds. Total = spending − refunds, never below 0 (`netSpentPaise`).
    case netSpend
    case refunds
    case income
    /// Income, spending and refunds. Total = income − net spending (what was kept).
    case flow

    func includes(_ t: TxnView) -> Bool {
        switch self {
        case .all: true
        case .counted: t.counts
        case .spend: t.isSpend
        case .netSpend: t.isSpend || t.isRefund
        case .refunds: t.isRefund
        case .income: t.isIncome
        case .flow: t.isSpend || t.isRefund || t.isIncome
        }
    }
}

/// The total shown at the top of a drill-down. `paise` is negative only for a net outflow
/// (`.counted` / `.all` lists with money both in and out) or a negative saving (`.flow`).
struct DrillTotal: Equatable {
    let label: String
    let paise: Int64
    let count: Int
    static let NET = "Money in − money out"
}

/// "Which transactions are behind this number?" (docs/specs/drill-down.md). Every field is
/// optional; set fields are ANDed. Summaries emit one for each element they show.
struct TxnFilter: Hashable, Identifiable {
    /// Epoch ms, inclusive.
    var from: Int64? = nil
    /// Epoch ms, exclusive.
    var to: Int64? = nil
    var direction: Direction? = nil
    var kinds: Set<Kind>? = nil
    var category: Category? = nil
    /// `Similarity.key` of the merchant, as recurring and patterns group them. "Unknown" never matches.
    var merchantKey: String? = nil
    var accountLast4: String? = nil
    /// An account with its linked cards (my-accounts spec): any of these last4s.
    var accounts: Set<String>? = nil
    /// ISO weekday, Monday = 1 ... Sunday = 7.
    var weekday: Int? = nil
    /// Local hour range [hourFrom, hourTo); wraps past midnight when hourFrom > hourTo (22..4 =
    /// 22:00–03:59). hourTo may be 24. Rows with an unknown time never match an hour range.
    var hourFrom: Int? = nil
    var hourTo: Int? = nil
    /// An explicit set, for anything easier to express as ids.
    var ids: Set<Int64>? = nil
    var title: String = "Transactions"
    var subtitle: String = ""
    /// Not in the spec's field list: the inclusion and sign rule of the summary (see `TxnBasis`).
    var basis: TxnBasis = .all

    var id: Self { self }

    func matches(_ t: TxnView, _ cal: Calendar) -> Bool {
        if let f = from, t.timestamp < f { return false }
        if let e = to, t.timestamp >= e { return false }
        if let ids, !ids.contains(t.id) { return false }
        if let d = direction, t.direction != d { return false }
        if let k = kinds, !k.contains(t.kind) { return false }
        if let c = category, t.category != c { return false }
        if let a = accountLast4, t.accountLast4 != a { return false }
        if let s = accounts, !(t.accountLast4.map(s.contains) ?? false) { return false }
        if !basis.includes(t) { return false }
        if let w = weekday, Self.isoWeekday(t.timestamp, cal) != w { return false }
        if hourFrom != nil || hourTo != nil {
            guard t.timeKnown else { return false }
            let h = cal.component(.hour, from: Clock.date(t.timestamp))
            if !Self.inHours(h, from: hourFrom ?? 0, to: hourTo ?? 24) { return false }
        }
        if let k = merchantKey, t.merchant == "Unknown" || Similarity.key(t.merchant) != k { return false }
        return true
    }

    /// Matching transactions, newest first.
    func apply(_ views: [TxnView], zone: TimeZone = .current) -> [TxnView] {
        let cal = Self.calendar(zone)
        return views.filter { matches($0, cal) }
            .sorted { $0.timestamp != $1.timestamp ? $0.timestamp > $1.timestamp : $0.id > $1.id }
    }

    /// The header total of `list` (already filtered), by the same rule as the tapped number.
    func total(_ list: [TxnView]) -> DrillTotal {
        func sum(_ p: (TxnView) -> Bool) -> Int64 { list.reduce(Int64(0)) { p($1) ? $0 + $1.amountPaise : $0 } }
        let spent = sum(\.isSpend), refunds = sum(\.isRefund), income = sum(\.isIncome)
        let counted = list.filter(\.counts)
        switch basis {
        case .spend: return DrillTotal(label: "Spent", paise: spent, count: counted.count)
        case .netSpend: return DrillTotal(label: refunds > 0 ? "Spent, after refunds" : "Spent", paise: max(spent - refunds, 0), count: counted.count)
        case .refunds: return DrillTotal(label: "Refunds", paise: refunds, count: counted.count)
        case .income: return DrillTotal(label: "Income", paise: income, count: counted.count)
        case .flow: return DrillTotal(label: "Kept (income − spending)", paise: income - max(spent - refunds, 0), count: counted.count)
        case .counted, .all:
            let out = counted.filter { $0.direction == .DEBIT }.reduce(Int64(0)) { $0 + $1.amountPaise }
            let inn = counted.filter { $0.direction == .CREDIT }.reduce(Int64(0)) { $0 + $1.amountPaise }
            if inn == 0 { return DrillTotal(label: "Paid out", paise: out, count: counted.count) }
            if out == 0 { return DrillTotal(label: "Received", paise: inn, count: counted.count) }
            return DrillTotal(label: DrillTotal.NET, paise: inn - out, count: counted.count)
        }
    }

    /// A narrower filter (breakdown chips): this one plus `ids`, same basis.
    func narrowed(to ids: Set<Int64>, title: String) -> TxnFilter {
        var f = self
        f.ids = self.ids.map { $0.intersection(ids) } ?? ids
        f.subtitle = [self.title, self.subtitle].filter { !$0.isEmpty }.joined(separator: " · ")
        f.title = title
        return f
    }

    // MARK: helpers

    static func calendar(_ zone: TimeZone) -> Calendar { var c = Calendar(identifier: .gregorian); c.timeZone = zone; return c }

    static func isoWeekday(_ ts: Int64, _ cal: Calendar) -> Int {
        let w = cal.component(.weekday, from: Clock.date(ts)) // 1 = Sunday
        return w == 1 ? 7 : w - 1
    }

    static func inHours(_ h: Int, from: Int, to: Int) -> Bool {
        from <= to ? (h >= from && h < to) : (h >= from || h < to)
    }

    /// [start, end) of a run of months in `zone`.
    static func range(_ first: YearMonth, _ last: YearMonth, zone: TimeZone) -> (Int64, Int64) {
        (first.startMs(zone), last.plus(1).startMs(zone))
    }

    static func month(_ m: YearMonth, zone: TimeZone, basis: TxnBasis, title: String, subtitle: String? = nil) -> TxnFilter {
        let (a, b) = range(m, m, zone: zone)
        return TxnFilter(from: a, to: b, title: title, subtitle: subtitle ?? m.label, basis: basis)
    }
}

extension YearMonth {
    /// Epoch ms of the first instant of this month in `zone`.
    func startMs(_ zone: TimeZone) -> Int64 {
        Clock.ms(TxnFilter.calendar(zone).date(from: DateComponents(year: year, month: month, day: 1))!)
    }
}

/// The time-of-day buckets shown on Insights (Night wraps past midnight: 22:00–04:59).
enum DayPart: String, CaseIterable {
    case morning = "Morning", afternoon = "Afternoon", evening = "Evening", night = "Night"
    var hours: (from: Int, to: Int) {
        switch self { case .morning: (5, 12); case .afternoon: (12, 17); case .evening: (17, 22); case .night: (22, 5) }
    }
    func total(_ byHour: [Int: Int64]) -> Int64 {
        byHour.reduce(Int64(0)) { TxnFilter.inHours($1.key, from: hours.from, to: hours.to) ? $0 + $1.value : $0 }
    }
}
