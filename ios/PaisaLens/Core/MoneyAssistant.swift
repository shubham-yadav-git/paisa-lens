import Foundation

// Balances, credit cards and upcoming bills (docs/specs/money-assistant.md). Pure functions over
// stored records, transactions and card events; the UI and the reminder scheduler call them.

private let DAY_MS: Int64 = 86_400_000

// MARK: 1. Balances

struct AccountBalance: Identifiable, Equatable {
    let last4: String
    let bank: String
    let balancePaise: Int64
    /// Timestamp of the record the balance came from.
    let asOf: Int64
    /// The user's nickname for the account.
    var nickname: String? = nil
    /// Type from My accounts (nil: not known).
    var type: AccountType? = nil
    /// The account and the debit cards linked to it: its drill-down includes them all.
    var members: Set<String> = []
    var isMealCard: Bool { Banks.isMealCard(bank) || type == .MEAL_CARD || type == .WALLET }
    var id: String { last4 }
    var shortName: String { "\(bank) ••\(last4)" }
    /// Nickname when set (tight rows).
    var displayName: String { nickname ?? shortName }
    /// The account's transactions, all time (the balance itself comes from the bank's message).
    var filter: TxnFilter {
        var f = TxnFilter(accountLast4: members.count > 1 ? nil : last4, title: nickname.map { "\($0) (\(shortName))" } ?? shortName,
                          subtitle: "All transactions · balance \(Amounts.format(balancePaise)) per the bank's latest message")
        if members.count > 1 { f.accounts = members; f.subtitle = "With linked cards · balance \(Amounts.format(balancePaise)) per the bank's latest message" }
        return f
    }
}

struct BalancesSummary: Equatable {
    /// Bank accounts, largest balance first.
    let accounts: [AccountBalance]
    let mealCards: [AccountBalance]
    /// Loan accounts whose outstanding amount a message gave (not in the bank total).
    var loans: [AccountBalance] = []
    let bankTotalPaise: Int64
    let cardDuesPaise: Int64
    /// Bank balances minus card dues; nil when there are no bank balances (the line is hidden).
    let netWorthPaise: Int64?
}

enum Balances {
    static let STALE_DAYS: Int64 = 60
    static let NET_WORTH_LABEL = "Bank balances minus card dues (from your SMS)"

    /// `records` with a balance and a last4; `cardLast4s` are known credit cards (their "Bal" is
    /// a limit, not money you have). `cardDuesPaise` is the unpaid credit-card total.
    /// `hiddenAccounts`: last4s the user hid ("Hide this account"): left out of the list and net worth.
    /// `book`: the user's accounts. "Not mine" accounts are left out; a linked debit card's
    /// balance message counts for its bank account (newest per account, so once in net worth);
    /// accounts the user typed as credit cards never show; loans show as outstanding.
    static func compute(records: [ParsedRecord], cardLast4s: Set<String> = [], cardDuesPaise: Int64 = 0,
                        hiddenAccounts: Set<String> = [], now: Int64, book: AccountBook = .empty) -> BalancesSummary {
        var newest: [String: ParsedRecord] = [:]
        for r in records {
            guard let l4 = r.accountLast4, r.balancePaise != nil, !hiddenAccounts.contains(l4) else { continue }
            if book.isNotMine(l4) { continue }
            // A card alert on a known credit card: its "Bal" is the limit. A bank account that
            // happens to share the last four digits still shows.
            if r.channel == .CARD && cardLast4s.contains(l4) { continue }
            let root = book.root(l4)
            if let a = root, a.typeSetByUser, a.type == .CREDIT_CARD { continue }
            let key = root?.last4 ?? l4
            if hiddenAccounts.contains(key) { continue }
            // Newest wins; on a tie the later record in the list wins.
            if let cur = newest[key], cur.timestamp > r.timestamp { continue }
            newest[key] = r
        }
        let all = newest.compactMap { key, r -> AccountBalance? in
            guard now - r.timestamp <= STALE_DAYS * DAY_MS else { return nil }
            let a = book.account(key)
            return AccountBalance(last4: key, bank: a?.bank ?? Banks.displayName(sender: r.sender, body: r.raw),
                                  balancePaise: r.balancePaise!, asOf: r.timestamp, nickname: a?.nickname,
                                  type: a?.type, members: book.members(of: key))
        }.sorted { $0.balancePaise != $1.balancePaise ? $0.balancePaise > $1.balancePaise : $0.last4 < $1.last4 }
        let loans = all.filter { $0.type == .LOAN }
        let held = all.filter { $0.type != .LOAN }
        let banks = held.filter { !$0.isMealCard }
        let total = banks.reduce(Int64(0)) { $0 + $1.balancePaise }
        return BalancesSummary(accounts: banks, mealCards: held.filter(\.isMealCard), loans: loans, bankTotalPaise: total,
                               cardDuesPaise: cardDuesPaise, netWorthPaise: banks.isEmpty ? nil : total - cardDuesPaise)
    }

    /// "as of today" / "as of yesterday" / "as of 3 days ago".
    static func ageLabel(asOf: Int64, now: Int64, zone: TimeZone = .current) -> String {
        let d = EpochDay.from(ms: now, zone: zone) - EpochDay.from(ms: asOf, zone: zone)
        switch d {
        case ..<1: return "as of today"
        case 1: return "as of yesterday"
        default: return "as of \(d) days ago"
        }
    }
}

// MARK: 2. Credit cards

enum CardPayStatus: Equatable {
    case paid
    case partlyPaid(Int64)
    case due
}

struct CardSummary: Identifiable, Equatable {
    let last4: String
    let issuer: String
    let statement: CardEvent?
    /// Nil without a statement.
    let status: CardPayStatus?
    let paidPaise: Int64
    /// Statement total still unpaid (0 when paid or no statement).
    let remainingPaise: Int64
    /// Due date minus today, in days; nil without a due date.
    let daysLeft: Int?
    let cycleSpendPaise: Int64
    let creditLimitPaise: Int64?
    let availableLimitPaise: Int64?
    /// (creditLimit − availableLimit) / creditLimit, nil unless both are known.
    let utilisation: Double?
    /// `cycleSpendPaise` counts debits after this timestamp.
    var cycleSince: Int64 = 0
    /// The payments counted in `paidPaise`.
    var paidIds: [Int64] = []
    /// The user's nickname for the card (My accounts).
    var nickname: String? = nil
    var id: String { last4 }
    var shortTitle: String { "\(issuer) ••\(last4)" }
    /// Nickname when set, else "HDFC ••1234".
    var title: String { nickname ?? shortTitle }
    /// Detail screens: "Travel card (HDFC ••1234)".
    var fullTitle: String { nickname.map { "\($0) (\(shortTitle))" } ?? shortTitle }

    /// "Spent since the statement" / "in the last 30 days".
    var cycleFilter: TxnFilter {
        TxnFilter(from: cycleSince + 1, direction: .DEBIT, kinds: [.PAYMENT], accountLast4: last4, title: title,
                  subtitle: statement == nil ? "Spent in the last 30 days" : "Spent since the statement (\(Fmt.short(cycleSince)))", basis: .counted)
    }
    var paidFilter: TxnFilter {
        TxnFilter(ids: Set(paidIds), title: "Payments to \(title)", subtitle: "Since the statement", basis: .counted)
    }
    /// Everything on the card, all time.
    var allFilter: TxnFilter { TxnFilter(accountLast4: last4, title: title, subtitle: "All transactions on this card") }
}

enum Cards {
    private static let CRED = Rx(#"\bcred\b"#, ignoreCase: true)

    /// One summary per card last4 that has any card event; cards with an unpaid due date first.
    /// `book`: cards marked "Not mine" are left out (dues, Upcoming, reminders); nicknames are applied.
    static func summaries(events: [CardEvent], txns: [TxnEntity], now: Int64, zone: TimeZone = .current, book: AccountBook = .empty) -> [CardSummary] {
        let today = EpochDay.from(ms: now, zone: zone)
        let byCard = events.filter { !book.isNotMine($0.cardLast4) }.orderedGroups { $0.cardLast4 }
        let out = byCard.map { (last4, list) -> CardSummary in
            let sorted = list.sorted { $0.timestamp != $1.timestamp ? $0.timestamp < $1.timestamp : $0.id < $1.id }
            // A later "is due" reminder for the same due date is the same bill: keep the first one,
            // so payments made between the two still count.
            let statement = billStatement(sorted)
            let issuer = sorted.last { $0.issuer != CardAlerts.UNKNOWN_ISSUER }?.issuer ?? CardAlerts.UNKNOWN_ISSUER
            let credit = sorted.last { $0.type == .CREDIT_LIMIT }?.amountPaise
            let avail = sorted.last { $0.type == .LIMIT }?.amountPaise
            var status: CardPayStatus? = nil, paid: Int64 = 0, remaining: Int64 = 0, paidIds: [Int64] = []
            if let s = statement {
                let p = paidTxns(statement: s, issuer: issuer, txns: txns, book: book)
                paid = p.reduce(Int64(0)) { $0 + $1.amountPaise }
                paidIds = p.map(\.id)
                status = self.status(totalDuePaise: s.amountPaise, paidPaise: paid)
                remaining = max(s.amountPaise - paid, 0)
            }
            return CardSummary(
                last4: last4, issuer: issuer, statement: statement, status: status, paidPaise: paid, remainingPaise: remaining,
                daysLeft: statement?.dueDate.map { Int($0 - today) },
                cycleSpendPaise: cycleSpend(last4: last4, since: statement?.timestamp ?? (now - 30 * DAY_MS), txns: txns),
                creditLimitPaise: credit, availableLimitPaise: avail,
                utilisation: utilisation(creditLimitPaise: credit, availableLimitPaise: avail),
                cycleSince: statement?.timestamp ?? (now - 30 * DAY_MS), paidIds: paidIds, nickname: book.nickname(last4))
        }
        return out.enumerated().sorted { a, b in
            let ka = sortKey(a.element), kb = sortKey(b.element)
            return ka != kb ? ka < kb : a.offset < b.offset
        }.map(\.element)
    }

    private static func sortKey(_ c: CardSummary) -> Int {
        if c.status != .paid, c.remainingPaise > 0, let d = c.daysLeft { return d }
        return Int.max
    }

    /// The current bill among one card's events: the latest statement, or the first one for its due date.
    static func billStatement(_ events: [CardEvent]) -> CardEvent? {
        let sorted = events.sorted { $0.timestamp != $1.timestamp ? $0.timestamp < $1.timestamp : $0.id < $1.id }
        guard let latest = sorted.last(where: { $0.type == .STATEMENT }) else { return nil }
        return latest.dueDate == nil ? latest : sorted.first { $0.type == .STATEMENT && $0.dueDate == latest.dueDate }
    }

    /// Paid ≥ total → Paid (a ₹0 statement is Paid); some payment → Partly paid; else Due.
    static func status(totalDuePaise: Int64, paidPaise: Int64) -> CardPayStatus {
        if paidPaise >= totalDuePaise { return .paid }
        return paidPaise > 0 ? .partlyPaid(paidPaise) : .due
    }

    /// Payments after the statement. BILL_PAYMENT credits on the card are the card's own record; a
    /// bill-payment debit from a bank account (counterparty naming the issuer or CRED) is the same
    /// money seen from the other side, so debits only count when the card reported no credit, and a
    /// debit matching another card's reported payment is that card's.
    static func paidSince(statement s: CardEvent, issuer: String, txns: [TxnEntity]) -> Int64 {
        paidTxns(statement: s, issuer: issuer, txns: txns).reduce(Int64(0)) { $0 + $1.amountPaise }
    }

    /// The payments `paidSince` adds up.
    /// With `book`: a CARD_BILL (account-rule) payment counts too: the card's own credit, a debit
    /// linked to it, or, when it is the user's only card, any card-bill debit from a bank account.
    static func paidTxns(statement s: CardEvent, issuer: String, txns: [TxnEntity], book: AccountBook = .empty) -> [TxnEntity] {
        let byId = book.isEmpty ? [:] : Dictionary(uniqueKeysWithValues: txns.map { ($0.id, $0) })
        func onCard(_ l4: String?) -> Bool { l4 == s.cardLast4 || (l4.map { book.same($0, s.cardLast4) } ?? false) && !book.isEmpty }
        let isBill: (TxnEntity) -> Bool = { $0.kind == .BILL_PAYMENT || (!book.isEmpty && $0.category == .CARD_BILL) }
        let after = txns.filter { $0.timestamp > s.timestamp && !$0.excluded && isBill($0) }
        let credits = after.filter { $0.direction == .CREDIT && onCard($0.accountLast4) }
        if credits.reduce(Int64(0), { $0 + $1.amountPaise }) > 0 { return credits }
        let issuerWord = issuer == CardAlerts.UNKNOWN_ISSUER ? nil : Rx("\\b" + NSRegularExpression.escapedPattern(for: issuerKeyword(issuer)) + "\\b", ignoreCase: true)
        // A debit that another card reported receiving (same amount within 3 days) paid that card.
        let otherCardCredits = txns.filter { isBill($0) && $0.direction == .CREDIT && !$0.excluded && !onCard($0.accountLast4) }
        let onlyCard = book.mineCreditCards.count == 1 && book.mineCreditCards[0].last4 == s.cardLast4
        return after.filter { t in
            guard t.direction == .DEBIT else { return false }
            // Someone else's account paying: not counted (the drill-down leaves it out too).
            if book.isNotMine(t.accountLast4) { return false }
            // A bank debit the parser filed under the card ("from A/c XX1234 towards Card XX4002").
            if !book.isEmpty && t.accountLast4 == s.cardLast4 && t.category == .CARD_BILL { return true }
            // A purchase on a credit card never pays a card bill.
            if !book.isEmpty && (onCard(t.accountLast4) || book.rootType(t.accountLast4) == .CREDIT_CARD) { return false }
            if let p = t.transferPeerId, let peer = byId[p] { return onCard(peer.accountLast4) }
            let byName = t.counterparty.map { CRED.contains($0) || (issuerWord?.contains($0) ?? false) } ?? false
            guard byName || (onlyCard && t.category == .CARD_BILL) else { return false }
            return !otherCardCredits.contains { $0.amountPaise == t.amountPaise && abs($0.timestamp - t.timestamp) <= 3 * 86_400_000 }
        }
    }

    /// "SBI Card" → "SBI", "IDFC FIRST" → "IDFC", "Bank of Baroda" stays whole.
    static func issuerKeyword(_ issuer: String) -> String {
        if issuer.hasPrefix("Bank of") { return issuer }
        return issuer.split(separator: " ").first.map(String.init) ?? issuer
    }

    /// PAYMENT debits on the card since `since` (exclusive).
    static func cycleSpend(last4: String, since: Int64, txns: [TxnEntity]) -> Int64 {
        // Exact last4: purchases are recorded on the card itself.
        txns.filter { $0.accountLast4 == last4 && $0.direction == .DEBIT && $0.kind == .PAYMENT && $0.category != .CARD_BILL && !$0.excluded && $0.timestamp > since }
            .reduce(Int64(0)) { $0 + $1.amountPaise }
    }

    static func utilisation(creditLimitPaise: Int64?, availableLimitPaise: Int64?) -> Double? {
        guard let c = creditLimitPaise, let a = availableLimitPaise, c > 0 else { return nil }
        return min(max(Double(c - a) / Double(c), 0), 1)
    }

    /// Unpaid statement totals, subtracted in the net-worth line.
    static func duesPaise(_ cards: [CardSummary]) -> Int64 {
        cards.filter { $0.status != .paid }.reduce(Int64(0)) { $0 + $1.remainingPaise }
    }
}

// MARK: 3. Upcoming bills

enum UpcomingGroup: String, CaseIterable, Identifiable {
    case thisWeek = "This week", laterThisMonth = "Later this month", nextMonth = "Next month"
    var id: String { rawValue }
}

struct PriceChange: Equatable {
    let fromPaise: Int64
    let toPaise: Int64
    var up: Bool { toPaise > fromPaise }
    var label: String { "Price went \(up ? "up" : "down") \(Amounts.format(fromPaise)) → \(Amounts.format(toPaise))" }
}

struct UpcomingItem: Identifiable, Equatable {
    let id: String
    let title: String
    let amountPaise: Int64
    /// Epoch day the payment is expected / due.
    let dueDay: Int64
    /// dueDay − today (negative = overdue).
    let days: Int
    let group: UpcomingGroup
    let cardLast4: String?
    let intervalDays: Int?
    let priceChange: PriceChange?
    /// Past payments behind it: the merchant's history, or the card's transactions.
    var history = TxnFilter()
    var isCardBill: Bool { cardLast4 != nil }
    /// Dismissal key: "card:<last4>" for a card bill, else the recurring merchant key.
    var dismissKey: String {
        if let l4 = cardLast4 { return DismissalKeys.card(l4) }
        return id.hasPrefix("sub.") ? String(id.dropFirst(4)) : DismissalKeys.merchant(title)
    }
}

enum Upcoming {
    static let AHEAD_DAYS = 35
    static let OVERDUE_DAYS = 7

    /// Overdue items and the next 7 days (today + 0…6) are "This week"; the rest of the current
    /// calendar month is "Later this month"; anything after that is "Next month".
    static func group(days: Int, dueDay: Int64, today: Int64) -> UpcomingGroup {
        if days <= 6 { return .thisWeek }
        let a = EpochDay.civil(dueDay), b = EpochDay.civil(today)
        return (a.year == b.year && a.month == b.month) ? .laterThisMonth : .nextMonth
    }

    static func inWindow(_ days: Int) -> Bool { days >= -OVERDUE_DAYS && days <= AHEAD_DAYS }

    /// ≥ 5% and ≥ ₹10 difference between the previous and the latest payment.
    static func priceChange(previousPaise p: Int64, latestPaise l: Int64) -> PriceChange? {
        let d = abs(l - p)
        guard p > 0, d >= 10_00, d * 100 >= p * 5 else { return nil }
        return PriceChange(fromPaise: p, toPaise: l)
    }

    /// `dismissed` leaves out skipped occurrences, "not a regular bill" merchants and hidden cards.
    static func items(recurring: [Recurring], txns: [TxnView], cards: [CardSummary], now: Int64, zone: TimeZone = .current,
                      dismissed: DismissalSet = .none) -> [UpcomingItem] {
        let today = EpochDay.from(ms: now, zone: zone)
        var out: [UpcomingItem] = []
        let spendsByKey = Dictionary(grouping: txns.filter { $0.isSpend && $0.merchant != "Unknown" }) { Similarity.key($0.merchant) }
        for r in recurring {
            let list = (spendsByKey[Similarity.key(r.merchant)] ?? []).sorted { $0.timestamp < $1.timestamp }
            let (last, previous) = latestOnSchedule(r, list)
            let next = last.timestamp + Int64(r.intervalDays) * DAY_MS
            let due = EpochDay.from(ms: next, zone: zone)
            let days = Int(due - today)
            guard inWindow(days) else { continue }
            out.append(UpcomingItem(id: "sub.\(Similarity.key(r.merchant))", title: r.merchant, amountPaise: last.amountPaise,
                                    dueDay: due, days: days, group: group(days: days, dueDay: due, today: today),
                                    cardLast4: nil, intervalDays: r.intervalDays,
                                    priceChange: previous.flatMap { priceChange(previousPaise: $0, latestPaise: last.amountPaise) },
                                    history: Insights.recurringFilter(r)))
        }
        for c in cards {
            guard let s = c.statement, let due = s.dueDate, c.status != .paid, c.remainingPaise > 0 else { continue }
            let days = Int(due - today)
            guard inWindow(days) else { continue }
            out.append(UpcomingItem(id: "card.\(c.last4)", title: c.nickname.map { "\($0) bill" } ?? "\(c.issuer) card ••\(c.last4)", amountPaise: c.remainingPaise,
                                    dueDay: due, days: days, group: group(days: days, dueDay: due, today: today),
                                    cardLast4: c.last4, intervalDays: nil, priceChange: nil, history: c.allFilter))
        }
        return out.filter { !dismissed.hides($0) }.enumerated().sorted { a, b in
            if a.element.dueDay != b.element.dueDay { return a.element.dueDay < b.element.dueDay }
            if a.element.amountPaise != b.element.amountPaise { return a.element.amountPaise > b.element.amountPaise }
            return a.offset < b.offset
        }.map(\.element)
    }

    /// Recurring detection only keeps payments within 10% of the usual amount, so after a price rise
    /// the newest payment is missing from it. Follow the merchant's payments forward from the last
    /// detected one while they stay on the beat; return the latest and the one before it.
    static func latestOnSchedule(_ r: Recurring, _ list: [TxnView]) -> (last: (timestamp: Int64, amountPaise: Int64), previousPaise: Int64?) {
        guard var i = list.lastIndex(where: { $0.timestamp == r.lastTimestamp }) else {
            return ((r.lastTimestamp, r.typicalPaise), nil)
        }
        let period = Double(r.intervalDays)
        let tolerance = period <= 14 ? 1.5 : period * 0.2
        var prev: Int64? = list[..<i].last { abs($0.amountPaise - r.typicalPaise) <= r.typicalPaise / 10 }?.amountPaise
        var j = i + 1
        while j < list.count {
            let gap = Double(list[j].timestamp - list[i].timestamp) / Double(DAY_MS)
            if gap > period + tolerance { break }
            let cur = list[i].amountPaise
            // Near the current amount, or a new price when it's the merchant's only later payment
            // (an unrelated big order at the same shop isn't a price change).
            let fits = abs(list[j].amountPaise - cur) <= cur / 10 || (j == i + 1 && j == list.count - 1)
            if abs(gap - period) <= tolerance && fits { prev = cur; i = j }
            j += 1
        }
        return ((list[i].timestamp, list[i].amountPaise), prev)
    }

    /// Home line: "3 bills due this week · ₹2,348".
    static func headline(_ items: [UpcomingItem]) -> String? {
        if items.isEmpty { return nil }
        let week = items.filter { $0.group == .thisWeek }
        let list = week.isEmpty ? items : week
        let total = list.reduce(Int64(0)) { $0 + $1.amountPaise }
        let n = list.count
        let what = "\(n) bill\(n == 1 ? "" : "s")"
        return week.isEmpty ? "\(what) in the next \(AHEAD_DAYS) days · \(Amounts.format(total))"
                            : "\(what) due this week · \(Amounts.format(total))"
    }
}

// MARK: Reminders

struct PlannedReminder: Equatable {
    /// Stable: rescheduling with the same id replaces the old notification.
    let id: String
    let title: String
    let body: String
    let day: Int64
    let hour: Int
}

enum ReminderPlan {
    static let PREFIX = "pl.bill."
    static let HOUR = 10
    static let MIN_RECURRING_PAISE: Int64 = 100_00
    /// iOS keeps at most 64 pending local notifications per app.
    static let MAX = 60

    /// `dismissed`: hidden cards, "not a regular bill" and skipped occurrences get no reminder.
    static func plan(cards: [CardSummary], upcoming: [UpcomingItem], now: Int64, zone: TimeZone = .current,
                     dismissed: DismissalSet = .none) -> [PlannedReminder] {
        var out: [PlannedReminder] = []
        func add(_ id: String, _ title: String, _ body: String, _ day: Int64) {
            if EpochDay.ms(day, hour: HOUR, zone: zone) > now { out.append(PlannedReminder(id: PREFIX + id, title: title, body: body, day: day, hour: HOUR)) }
        }
        for c in cards {
            guard let s = c.statement, let due = s.dueDate, c.status != .paid, c.remainingPaise > 0 else { continue }
            if dismissed.hidesCard(c.last4) || dismissed.hidesBill(DismissalKeys.card(c.last4), day: due) { continue }
            let minText = s.minDuePaise.flatMap { $0 > 0 ? " (minimum \(Amounts.format($0)))" : nil } ?? ""
            for d in [3, 1] {
                let what = c.nickname.map { "\($0) (card ••\(c.last4))" } ?? "card ••\(c.last4)"
                add("card.\(c.last4).\(due).d\(d)", "\(c.nickname ?? "\(c.issuer) card") bill due \(d == 1 ? "tomorrow" : "in \(d) days")",
                    "\(Amounts.format(c.remainingPaise)) due on \(dayLabel(due))\(minText) for \(what).", due - Int64(d))
            }
        }
        for u in upcoming where !u.isCardBill && u.amountPaise >= MIN_RECURRING_PAISE && !dismissed.hides(u) {
            add("\(u.id).\(u.dueDay)", "\(u.title) payment expected tomorrow",
                "Usually about \(Amounts.format(u.amountPaise)). From your past payments.", u.dueDay - 1)
        }
        return Array(out.sorted { $0.day != $1.day ? $0.day < $1.day : $0.id < $1.id }.prefix(MAX))
    }

    static func dayLabel(_ day: Int64) -> String {
        let c = EpochDay.civil(day)
        let m = ["Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"][c.month - 1]
        return "\(c.day) \(m)"
    }
}
