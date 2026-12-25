import SwiftUI

/// Screens reachable from Overview: balances, credit cards and upcoming bills.
enum MoneyRoute: Hashable {
    case balances, cards, card(String), upcoming

    /// DEBUG -PLScreen values (screenshots).
    static func from(_ s: String?) -> [MoneyRoute] {
        switch s {
        case "balances": return [.balances]
        case "cards": return [.cards]
        case "card": return [.cards, .card("")]
        case "upcoming": return [.upcoming]
        default: return []
        }
    }
}

extension Fmt {
    /// "today", "tomorrow", "in 4 days", "2 days overdue".
    static func days(_ d: Int) -> String {
        switch d {
        case 0: return "today"
        case 1: return "tomorrow"
        case -1: return "1 day overdue"
        case ..<0: return "\(-d) days overdue"
        default: return "in \(d) days"
        }
    }
    static func epochDay(_ day: Int64) -> String { Fmt.short(EpochDay.ms(day, hour: 12, zone: .current)) }
}

/// The three Home cards (balances, credit cards, upcoming). Based on today, not the selected month.
struct MoneySection: View {
    @EnvironmentObject var model: AppModel
    @EnvironmentObject var repo: Repository

    var body: some View {
        let _ = repo.version
        let cards = model.cardSummaries
        let bal = model.balances(cards: cards)
        let upcoming = model.upcoming(cards: cards)
        let now = Clock.nowMs()

        if let headline = Upcoming.headline(upcoming) {
            NavigationLink(value: MoneyRoute.upcoming) {
                HStack(spacing: 12) {
                    Image(systemName: "calendar.badge.clock").font(.title3).foregroundStyle(Brand.primary)
                    VStack(alignment: .leading, spacing: 2) {
                        Text("Upcoming").font(.subheadline.weight(.semibold))
                        Text(headline).font(.footnote).foregroundStyle(Brand.muted)
                    }
                    Spacer(); Image(systemName: "chevron.right").foregroundStyle(Brand.muted)
                }
                .padding(16).background(Brand.surface, in: RoundedRectangle(cornerRadius: 18, style: .continuous))
            }.buttonStyle(.plain)
        }

        if !bal.accounts.isEmpty || !bal.mealCards.isEmpty {
            NavigationLink(value: MoneyRoute.balances) {
                Card {
                    header("Balances", icon: "building.columns")
                    ForEach(bal.accounts.prefix(3)) { a in balanceRow(a, now: now) }
                    if let nw = bal.netWorthPaise {
                        Divider()
                        HStack(alignment: .firstTextBaseline) {
                            Text("Net worth").font(.subheadline.weight(.semibold))
                            Spacer()
                            Text(Amounts.format(nw)).font(.headline).monospacedDigit()
                        }
                        Text(Balances.NET_WORTH_LABEL).font(.caption).foregroundStyle(Brand.muted)
                    } else if let m = bal.mealCards.first {
                        balanceRow(m, now: now)
                    }
                }
            }.buttonStyle(.plain)
        }

        if !cards.isEmpty {
            NavigationLink(value: MoneyRoute.cards) {
                Card {
                    header("Credit cards", icon: "creditcard")
                    ForEach(cards.prefix(3)) { c in
                        HStack {
                            Text(c.title).font(.subheadline)
                            Spacer()
                            CardStatusChip(card: c)
                        }
                    }
                }
            }.buttonStyle(.plain)
        }
    }

    private func header(_ title: String, icon: String) -> some View {
        HStack {
            Label(title, systemImage: icon).font(.headline).foregroundStyle(.primary)
            Spacer()
            Image(systemName: "chevron.right").foregroundStyle(Brand.muted)
        }
    }

    private func balanceRow(_ a: AccountBalance, now: Int64) -> some View {
        HStack(alignment: .firstTextBaseline) {
            VStack(alignment: .leading, spacing: 1) {
                Text("\(a.bank) ••\(a.last4)").font(.subheadline)
                Text(Balances.ageLabel(asOf: a.asOf, now: now)).font(.caption2).foregroundStyle(Brand.muted)
            }
            Spacer()
            Text(Amounts.format(a.balancePaise)).font(.subheadline.weight(.semibold)).monospacedDigit()
        }
    }
}

struct CardStatusChip: View {
    let card: CardSummary
    var body: some View {
        let (text, color): (String, Color) = {
            switch card.status {
            case .paid?: return ("Paid", Brand.secondary)
            case .partlyPaid(let p)?: return ("Partly paid \(Amounts.format(p))", Color.orange)
            case .due?:
                let when = card.daysLeft.map { " · \(Fmt.days($0))" } ?? ""
                return ("\(Amounts.format(card.remainingPaise)) due\(when)", (card.daysLeft ?? 99) <= 3 ? Brand.tertiary : Brand.primary)
            case nil: return ("No statement yet", Brand.muted)
            }
        }()
        Text(text).font(.caption.weight(.semibold)).monospacedDigit().lineLimit(1).minimumScaleFactor(0.8)
            .padding(.horizontal, 8).padding(.vertical, 3)
            .foregroundStyle(color)
            .background(color.opacity(0.12), in: Capsule())
    }
}

struct BalancesView: View {
    @EnvironmentObject var model: AppModel
    @EnvironmentObject var repo: Repository

    var body: some View {
        let _ = repo.version
        let cards = model.cardSummaries
        let bal = model.balances(cards: cards)
        let now = Clock.nowMs()
        List {
            if let nw = bal.netWorthPaise {
                Section {
                    VStack(alignment: .leading, spacing: 4) {
                        Text("Net worth").font(.subheadline.weight(.medium))
                        Text(Amounts.format(nw)).font(.system(size: 30, weight: .bold, design: .rounded)).monospacedDigit()
                        Text("\(Amounts.format(bal.bankTotalPaise)) in banks − \(Amounts.format(bal.cardDuesPaise)) card dues").font(.caption).monospacedDigit()
                        Text(Balances.NET_WORTH_LABEL).font(.caption).foregroundStyle(Brand.onPrimaryContainer.opacity(0.75))
                    }
                    .foregroundStyle(Brand.onPrimaryContainer)
                    .listRowBackground(Brand.primaryContainer)
                }
            }
            if !bal.accounts.isEmpty {
                Section("Bank accounts") { ForEach(bal.accounts) { row($0, now) } }
            }
            if !bal.mealCards.isEmpty {
                Section("Meal card") { ForEach(bal.mealCards) { row($0, now) } }
            }
            Section {} footer: {
                Text("The balance in each account's newest bank message. Balances older than \(Balances.STALE_DAYS) days are hidden. Credit-card limits aren't counted as money you have.")
            }
        }
        .navigationTitle("Balances").navigationBarTitleDisplayMode(.inline)
        .toolbar(.visible, for: .navigationBar)
    }

    private func row(_ a: AccountBalance, _ now: Int64) -> some View {
        HStack {
            VStack(alignment: .leading, spacing: 2) {
                Text("\(a.bank) ••\(a.last4)").font(.subheadline.weight(.medium))
                Text(Balances.ageLabel(asOf: a.asOf, now: now)).font(.caption).foregroundStyle(Brand.muted)
            }
            Spacer()
            Text(Amounts.format(a.balancePaise)).font(.subheadline.weight(.semibold)).monospacedDigit()
        }
    }
}

struct CardsListView: View {
    @EnvironmentObject var model: AppModel
    @EnvironmentObject var repo: Repository

    var body: some View {
        let _ = repo.version
        let cards = model.cardSummaries
        List {
            Section {
                ForEach(cards) { c in
                    NavigationLink(value: MoneyRoute.card(c.last4)) {
                        VStack(alignment: .leading, spacing: 6) {
                            HStack {
                                Image(systemName: "creditcard").foregroundStyle(Brand.primary)
                                Text(c.title).font(.subheadline.weight(.semibold))
                                Spacer()
                            }
                            CardStatusChip(card: c)
                            Text("Spent this cycle \(Amounts.format(c.cycleSpendPaise))").font(.caption).foregroundStyle(Brand.muted).monospacedDigit()
                        }.padding(.vertical, 4)
                    }
                }
            } footer: {
                Text("From your card statement and limit SMS. Paid when a bill payment of at least the total due arrives after the statement.")
            }
        }
        .navigationTitle("Credit cards").navigationBarTitleDisplayMode(.inline)
        .toolbar(.visible, for: .navigationBar)
    }
}

struct CardDetailView: View {
    let last4: String
    @EnvironmentObject var model: AppModel
    @EnvironmentObject var repo: Repository

    var body: some View {
        let _ = repo.version
        let all = model.cardSummaries
        if let c = all.first(where: { $0.last4 == last4 }) ?? (last4.isEmpty ? all.first : nil) {
            let txns = repo.allTxns.filter { $0.accountLast4 == c.last4 }.prefix(10)
            List {
                Section {
                    if let s = c.statement {
                        HStack {
                            Text("Total due").font(.subheadline)
                            Spacer()
                            Text(Amounts.format(s.amountPaise)).font(.headline).monospacedDigit()
                        }
                        if let m = s.minDuePaise { line("Minimum due", Amounts.format(m)) }
                        if let due = s.dueDate, let d = c.daysLeft { line("Due date", "\(Fmt.epochDay(due)) · \(Fmt.days(d))") }
                        HStack { Text("Status").font(.subheadline); Spacer(); CardStatusChip(card: c) }
                        if c.status != .paid && c.paidPaise > 0 { line("Still to pay", Amounts.format(c.remainingPaise)) }
                        line("Statement received", Fmt.day(s.timestamp))
                    } else {
                        Text("No statement SMS yet. Totals appear when the bank sends one.").font(.footnote).foregroundStyle(Brand.muted)
                    }
                } header: { Text("Latest statement") }

                Section {
                    line(c.statement == nil ? "Spent in the last 30 days" : "Spent since the statement", Amounts.format(c.cycleSpendPaise))
                    if let u = c.utilisation, let cl = c.creditLimitPaise, let av = c.availableLimitPaise {
                        VStack(alignment: .leading, spacing: 6) {
                            HStack {
                                Text("Limit used").font(.subheadline)
                                Spacer()
                                Text("\(Int((u * 100).rounded()))%").font(.subheadline.weight(.semibold)).monospacedDigit()
                            }
                            ProgressView(value: u).tint(u >= 0.8 ? Brand.tertiary : (u >= 0.3 ? Color.orange : Brand.teal))
                            Text("\(Amounts.format(av)) available of \(Amounts.format(cl))").font(.caption).foregroundStyle(Brand.muted).monospacedDigit()
                        }.padding(.vertical, 2)
                    } else {
                        if let av = c.availableLimitPaise { line("Available limit", Amounts.format(av)) }
                        if let cl = c.creditLimitPaise { line("Credit limit", Amounts.format(cl)) }
                    }
                } header: { Text("This cycle") }

                if !txns.isEmpty {
                    Section("Recent on this card") { ForEach(Array(txns)) { TxnRow(t: $0) } }
                }
            }
            .navigationTitle(c.title).navigationBarTitleDisplayMode(.inline)
            .toolbar(.visible, for: .navigationBar)
        } else {
            Text("Card not found").foregroundStyle(Brand.muted)
        }
    }

    private func line(_ k: String, _ v: String) -> some View {
        HStack { Text(k).font(.subheadline); Spacer(); Text(v).font(.subheadline.weight(.medium)).monospacedDigit() }
    }
}

struct UpcomingView: View {
    @EnvironmentObject var model: AppModel
    @EnvironmentObject var repo: Repository

    var body: some View {
        let _ = repo.version
        let items = model.upcoming(cards: model.cardSummaries)
        List {
            if items.isEmpty {
                Text("Nothing expected in the next \(Upcoming.AHEAD_DAYS) days.").foregroundStyle(Brand.muted)
            }
            ForEach(UpcomingGroup.allCases) { g in
                let list = items.filter { $0.group == g }
                if !list.isEmpty {
                    Section {
                        ForEach(list) { row($0) }
                    } header: {
                        HStack {
                            Text(g.rawValue)
                            Spacer()
                            Text(Amounts.format(list.reduce(Int64(0)) { $0 + $1.amountPaise })).monospacedDigit()
                        }
                    }
                }
            }
            Section {} footer: {
                Text("Regular payments are predicted from your history; card bills come from statement SMS. Overdue up to \(Upcoming.OVERDUE_DAYS) days are kept here.")
            }
        }
        .navigationTitle("Upcoming").navigationBarTitleDisplayMode(.inline)
        .toolbar(.visible, for: .navigationBar)
    }

    private func row(_ u: UpcomingItem) -> some View {
        HStack(alignment: .top, spacing: 12) {
            Image(systemName: u.isCardBill ? "creditcard" : "repeat")
                .foregroundStyle(Brand.primary).frame(width: 24).padding(.top, 2)
            VStack(alignment: .leading, spacing: 2) {
                Text(u.title).font(.subheadline.weight(.medium)).lineLimit(1)
                Text("\(Fmt.epochDay(u.dueDay)) · \(Fmt.days(u.days))")
                    .font(.caption).foregroundStyle(u.days < 0 ? Brand.tertiary : Brand.muted)
                if let p = u.priceChange {
                    Label(p.label, systemImage: p.up ? "arrow.up.right" : "arrow.down.right")
                        .font(.caption.weight(.medium)).foregroundStyle(p.up ? Brand.tertiary : Brand.secondary)
                }
            }
            Spacer()
            Text((u.isCardBill ? "" : "~") + Amounts.format(u.amountPaise)).font(.subheadline.weight(.semibold)).monospacedDigit()
        }.padding(.vertical, 2)
    }
}

extension View {
    func moneyDestinations() -> some View {
        navigationDestination(for: MoneyRoute.self) { r in
            switch r {
            case .balances: BalancesView()
            case .cards: CardsListView()
            case .card(let l4): CardDetailView(last4: l4)
            case .upcoming: UpcomingView()
            }
        }
    }
}
