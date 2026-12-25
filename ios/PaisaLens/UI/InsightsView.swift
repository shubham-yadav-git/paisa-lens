import SwiftUI
import Charts

struct InsightsView: View {
    @EnvironmentObject var model: AppModel
    @EnvironmentObject var repo: Repository
    @State private var showBudgets = false
    @State private var showOverview = true
    @AppStorage("patternsPeriod") private var period = 6   // 0 = all time
    @State private var path = NavigationPath()

    var body: some View {
        let views = repo.views
        let ins = Insights()
        let inMonth = repo.cached("inMonth", model.month) { views.filter { ins.monthOf($0.timestamp) == model.month } }
        let weekday = repo.cached("weekday", model.month) { ins.byWeekday(inMonth) }
        let hours = repo.cached("hours", model.month) { ins.byHour(inMonth) }
        let recurring = model.recurring
        let summary = repo.cached("summary", model.month) { ins.summary(views, model.month) }
        let budgets = BudgetStatus.compute(budgets: repo.budgets, summary: summary)

        NavigationStack(path: $path) {
            VStack(spacing: 0) {
                BrandHeader()
                ScrollView {
                    VStack(alignment: .leading, spacing: 8) {
                        Picker("View", selection: $showOverview) {
                            Text("Overview").tag(true)
                            Text("By month").tag(false)
                        }
                        .pickerStyle(.segmented).padding(.top, 8)
                        if showOverview {
                            PatternsOverview(o: repo.cached("patterns", period) { Patterns().overview(views, end: YearMonth.now(), months: period == 0 ? nil : period) },
                                             period: $period, push: { path.append($0) })
                        } else {
                            MonthSwitcher()
                            Button { showBudgets = true } label: {
                                HStack {
                                    Image(systemName: "indianrupeesign.gauge.chart.lefthalf.righthalf").foregroundStyle(Brand.primary)
                                    VStack(alignment: .leading) {
                                        Text("Budgets").font(.headline)
                                        Text(budgets.isEmpty ? "Set monthly limits, checked on this iPhone" : "\(budgets.count) budget\(budgets.count > 1 ? "s" : "") set")
                                            .font(.footnote).foregroundStyle(Brand.muted)
                                    }
                                    Spacer(); Image(systemName: "chevron.right").foregroundStyle(Brand.muted)
                                }.padding(16).background(Brand.surface, in: RoundedRectangle(cornerRadius: 18))
                            }.buttonStyle(.plain)

                            ForEach(budgets) { b in
                                NavigationLink(value: b.filter) {
                                    VStack(alignment: .leading, spacing: 4) {
                                        HStack {
                                            Text(b.category.map { "\($0.emoji) \($0.label)" } ?? "Overall")
                                            Spacer()
                                            Text("\(Amounts.format(b.spentPaise)) / \(Amounts.format(b.limitPaise))").font(.caption).monospacedDigit()
                                            Image(systemName: "chevron.right").font(.caption2).foregroundStyle(Brand.muted)
                                        }.font(.subheadline)
                                        ProgressView(value: min(b.fraction, 1)).tint(b.level == 100 ? Brand.tertiary : (b.level == 80 ? Color.orange : Brand.teal))
                                    }.padding(.vertical, 4).contentShape(Rectangle())
                                }.buttonStyle(.plain)
                            }

                            SectionTitle("By day of week")
                            Chart(Weekday.allCases, id: \.rawValue) { d in
                                BarMark(x: .value("Day", d.short), y: .value("Spent", Double(weekday[d] ?? 0) / 100))
                                    .foregroundStyle(d == .SAT || d == .SUN ? Brand.coral : Brand.teal).cornerRadius(5)
                            }
                            .chartYAxis { AxisMarks { v in AxisGridLine(); AxisValueLabel { if let x = v.as(Double.self) { Text(Amounts.short(Int64(x * 100))) } } } }
                            .chartTap { label in
                                if let i = ChartPick.index(Weekday.allCases.map(\.short), label) { path.append(ins.weekdayFilter(model.month, Weekday.allCases[i])) }
                            }
                            .frame(height: 150)
                            Text("Tap a day to see its payments.").font(.caption2).foregroundStyle(Brand.muted)

                            SectionTitle("By time of day")
                            let values = DayPart.allCases.map { ($0, $0.total(hours)) }
                            let max = values.map(\.1).max() ?? 0
                            if max == 0 {
                                Text("Not enough timed payments yet. Statement rows and pasted messages without a time are left out.").font(.footnote).foregroundStyle(Brand.muted)
                            } else {
                                ForEach(values, id: \.0) { v in
                                    NavigationLink(value: ins.dayPartFilter(model.month, v.0)) {
                                        BarRow(label: v.0.rawValue, value: v.1, max: max, color: Brand.series[2]).contentShape(Rectangle())
                                    }.buttonStyle(.plain)
                                }
                            }

                            SectionTitle("Regular payments & subscriptions")
                            if recurring.isEmpty {
                                Text("None found yet. They show up after a payment repeats at a steady interval.").font(.footnote).foregroundStyle(Brand.muted)
                            }
                            ForEach(recurring) { r in
                                NavigationLink(value: recurringFilter(r)) {
                                    HStack {
                                        VStack(alignment: .leading, spacing: 2) {
                                            Text(r.merchant).font(.subheadline.weight(.medium))
                                            Text("\(every(r.intervalDays)) · seen \(r.occurrences)× · next around \(Fmt.short(r.nextExpected))").font(.caption).foregroundStyle(Brand.muted)
                                        }
                                        Spacer()
                                        Text(Amounts.format(r.typicalPaise)).font(.subheadline.weight(.semibold)).monospacedDigit()
                                        Image(systemName: "chevron.right").font(.caption2).foregroundStyle(Brand.muted)
                                    }.padding(.vertical, 4).contentShape(Rectangle())
                                }.buttonStyle(.plain)
                            }
                        }
                    }
                    .padding(.horizontal, 16).padding(.bottom, 24)
                }
            }
            .background(Brand.background)
            .toolbar(.hidden, for: .navigationBar)
            .sheet(isPresented: $showBudgets) { NavigationStack { BudgetsView() } }
            .drillDestinations()
            .moneyDestinations()
            .onAppear {
                #if DEBUG
                if let s = model.demoScreen, s.hasPrefix("drillMonth") || s.hasPrefix("drillPat") { showOverview = s.hasPrefix("drillPat") }
                if let f = DemoDrill.filter(model.demoScreen, model: model, insightsTab: true) { model.demoScreen = nil; path.append(f) }
                #endif
            }
        }
    }

    private func recurringFilter(_ r: Recurring) -> TxnFilter {
        var f = Insights.recurringFilter(r)
        f.subtitle = "All payments · typically \(Amounts.format(r.typicalPaise)), \(every(r.intervalDays).lowercased())"
        return f
    }

    private func every(_ d: Int) -> String {
        switch d { case 7: "Weekly"; case 14: "Every 2 weeks"; case 30: "Monthly"; case 91: "Quarterly"; case 365: "Yearly"; default: "Every \(d) days" }
    }
}

struct BudgetsView: View {
    @EnvironmentObject var repo: Repository
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        Form {
            Section {
                BudgetField(label: "Overall", key: "ALL")
            } footer: { Text("Monthly limits. Progress shows on Overview and Insights; it's all calculated on this iPhone.") }
            Section("By category") {
                ForEach(Category.allCases.filter(\.isSpending)) { c in BudgetField(label: "\(c.emoji) \(c.label)", key: c.rawValue) }
            }
        }
        .navigationTitle("Budgets").navigationBarTitleDisplayMode(.inline)
        .toolbar { ToolbarItem(placement: .confirmationAction) { Button("Done") { dismiss() } } }
    }
}

private struct BudgetField: View {
    let label: String
    let key: String
    @EnvironmentObject var repo: Repository
    @State private var text = ""

    var body: some View {
        HStack {
            Text(label)
            Spacer()
            Text("₹").foregroundStyle(Brand.muted)
            TextField("No limit", text: $text).keyboardType(.numberPad).multilineTextAlignment(.trailing).frame(width: 110)
                .onChange(of: text) { _, v in
                    let digits = String(v.filter(\.isNumber).prefix(9))
                    if digits != v { text = digits; return }
                    repo.setBudget(Category(rawValue: key), Int64(digits).map { $0 * 100 })
                }
        }
        .onAppear { text = repo.budgets[key].map { String($0 / 100) } ?? "" }
    }
}

/// The "Overview" half of Insights: the overall picture across many months (PatternsSection.kt).
private struct PatternsOverview: View {
    let o: PatternOverview
    @Binding var period: Int
    let push: (TxnFilter) -> Void
    private static let periods: [(Int, String)] = [(3, "3 months"), (6, "6 months"), (12, "12 months"), (0, "All time")]

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 6) {
                ForEach(Self.periods, id: \.0) { p, label in
                    let on = period == p
                    Button { period = p } label: {
                        Text(label).font(.footnote.weight(.medium)).lineLimit(1)
                            .padding(.horizontal, 10).padding(.vertical, 7).frame(maxWidth: .infinity)
                            .foregroundStyle(on ? Brand.onSecondaryContainer : Brand.muted)
                            .background(on ? Brand.secondaryContainer : Color.clear, in: Capsule())
                            .overlay(Capsule().stroke(on ? Color.clear : Brand.muted.opacity(0.35)))
                    }
                    .buttonStyle(.plain)
                    .accessibilityAddTraits(on ? .isSelected : [])
                }
            }
            .padding(.top, 4)

            if o.isEmpty {
                EmptyState(title: "No patterns yet", message: "Add some transactions (SMS, statements or emails) and your patterns appear here.") { EmptyView() }
            } else {
                content
            }
        }
    }

    @ViewBuilder private var content: some View {
        Text(o.monthsCovered == 1 ? "This month" : "\(Self.monthLabel(o.from)) – \(Self.monthLabel(o.to))")
            .font(.caption.weight(.medium)).foregroundStyle(Brand.muted).padding(.top, 4)
        HStack(spacing: 8) {
            NavigationLink(value: o.avgSpendFilter) {
                StatTile(label: "Spend / month", value: Amounts.format(o.avgMonthlySpendPaise), accent: Brand.primary)
            }.buttonStyle(.plain)
            NavigationLink(value: o.avgIncomeFilter) {
                StatTile(label: "Income / month", value: Amounts.format(o.avgMonthlyIncomePaise), accent: Brand.secondary)
            }.buttonStyle(.plain)
            NavigationLink(value: o.savedFilter) {
                StatTile(label: "Saved", value: o.savingsRatePct.map { "\($0)%" } ?? "–", accent: (o.savingsRatePct ?? 0) < 0 ? Brand.tertiary : .primary)
            }.buttonStyle(.plain)
            .frame(maxWidth: 96)
        }

        SectionTitle("What stands out")
        ForEach(o.highlights) { h in InsightRow(insight: h) }

        if o.monthsCovered > 1 {
            SectionTitle("Spending by month")
            let bars = Array(o.monthly.suffix(12))
            let running = YearMonth.now()
            Chart(Array(bars.enumerated()), id: \.offset) { _, e in
                BarMark(x: .value("Month", Self.monthLabel(e.0)), y: .value("Spent", Double(e.1) / 100))
                    .foregroundStyle(e.0 == o.highestMonth?.0 ? Brand.teal : Brand.mint).cornerRadius(5)
                    .opacity(e.0 == running ? 0.45 : 1)   // still running: not in averages or highest/lowest
            }
            .chartXAxis { AxisMarks { v in AxisValueLabel { if let s = v.as(String.self) { Text(bars.count > 6 ? String(s.prefix(1)) : String(s.prefix(3))) } } } }
            .chartYAxis { AxisMarks { v in AxisGridLine(); AxisValueLabel { if let d = v.as(Double.self) { Text(Amounts.short(Int64(d * 100))) } } } }
            .chartTap { label in
                if let i = ChartPick.index(bars.map { Self.monthLabel($0.0) }, label) { push(o.monthFilter(bars[i].0)) }
            }
            .frame(height: 160)
            HStack(spacing: 12) {
                if let (m, v) = o.highestMonth {
                    NavigationLink(value: o.monthFilter(m)) {
                        Text("Highest \(Self.monthLabel(m)) (\(Amounts.format(v)))").underline()
                    }.buttonStyle(.plain)
                }
                if let (m, v) = o.lowestMonth {
                    NavigationLink(value: o.monthFilter(m)) {
                        Text("Lowest \(Self.monthLabel(m)) (\(Amounts.format(v)))").underline()
                    }.buttonStyle(.plain)
                }
            }
            .font(.caption).foregroundStyle(Brand.muted).padding(.top, 2)
            Text("Tap a month to see its spending.").font(.caption2).foregroundStyle(Brand.muted)
        }

        SectionTitle("Where it goes")
        let maxCat = o.categories.first?.totalPaise ?? 1
        ForEach(Array(o.categories.prefix(8).enumerated()), id: \.element.id) { i, c in
            NavigationLink(value: o.categoryFilter(c.category)) {
                CategoryShareRow(share: c, max: maxCat, color: Brand.series[i % Brand.series.count]).contentShape(Rectangle())
            }.buttonStyle(.plain)
        }
        if o.categories.contains(where: { $0.changePct != nil }) {
            Text("↑↓ recent months against the months before.").font(.caption2).foregroundStyle(Brand.muted)
        }

        if !o.merchants.isEmpty {
            SectionTitle("Top merchants")
            ForEach(o.merchants) { m in
                NavigationLink(value: o.merchantFilter(m)) {
                HStack {
                    VStack(alignment: .leading, spacing: 2) {
                        Text(m.merchant).font(.subheadline.weight(.medium)).lineLimit(1)
                        Text("\(m.count) payment\(m.count > 1 ? "s" : "") · about \(Amounts.format(m.avgPaise)) each").font(.caption).foregroundStyle(Brand.muted)
                    }
                    Spacer()
                    Text(Amounts.format(m.totalPaise)).font(.subheadline.weight(.semibold)).monospacedDigit()
                    Image(systemName: "chevron.right").font(.caption2).foregroundStyle(Brand.muted)
                }.padding(.vertical, 4).contentShape(Rectangle())
                }.buttonStyle(.plain)
            }
        }

        SectionTitle("Habits")
        Card {
            habit("Payments", "\(o.paymentsPerMonth) a month, \(Amounts.format(o.avgPaymentPaise)) on average", o.paymentsFilter)
            habit("Small payments (under ₹200)", "\(o.smallCount) · \(Amounts.format(o.smallPerMonthPaise)) a month", o.smallFilter)
            if let r = o.weekendDayVsWeekday { habit("Weekend day vs weekday", String(format: "%.1f×", r), o.weekendFilter) }
            if let d = o.topWeekday { habit("Biggest day", Self.weekdayName(d), o.weekdayFilter(d)) }
            if let h = o.peakHour { habit("Busiest time", "around \(Patterns.hourLabel(h))", o.hourFilter(h)) }
            if o.lateNightPct > 0 { habit("Late night (10 pm – 4 am)", "\(o.lateNightPct)% of timed spending", o.lateFilter) }
            if o.recurringCount > 0 { habit("Fixed commitments", "\(Amounts.format(o.recurringMonthlyPaise)) a month (\(o.recurringCount))", o.recurringFilter) }
        }

        if !o.biggest.isEmpty {
            HStack(alignment: .lastTextBaseline) {
                SectionTitle("Biggest payments")
                Spacer()
                NavigationLink(value: o.biggestFilter) { Text("See all").font(.caption.weight(.semibold)) }
            }
            ForEach(o.biggest, id: \.id) { t in
                NavigationLink(value: t.id) {
                HStack(spacing: 12) {
                    Text(t.category.emoji).font(.title3)
                    VStack(alignment: .leading, spacing: 2) {
                        Text(t.merchant).font(.subheadline.weight(.medium)).lineLimit(1)
                        Text(Fmt.day(t.timestamp)).font(.caption).foregroundStyle(Brand.muted)
                    }
                    Spacer()
                    Text(Amounts.format(t.amountPaise)).font(.subheadline.weight(.semibold)).monospacedDigit()
                    Image(systemName: "chevron.right").font(.caption2).foregroundStyle(Brand.muted)
                }.padding(.vertical, 4).contentShape(Rectangle())
                }.buttonStyle(.plain)
            }
        }
    }

    private func habit(_ label: String, _ value: String, _ filter: TxnFilter) -> some View {
        NavigationLink(value: filter) {
            HStack(alignment: .firstTextBaseline) {
                Text(label).font(.subheadline).fixedSize(horizontal: true, vertical: false)
                Spacer(minLength: 12)
                Text(value).font(.subheadline.weight(.medium)).multilineTextAlignment(.trailing)
                Image(systemName: "chevron.right").font(.caption2).foregroundStyle(Brand.muted)
            }.padding(.vertical, 2).contentShape(Rectangle())
        }.buttonStyle(.plain)
    }

    private static func monthLabel(_ m: YearMonth) -> String { "\(m.monthName.prefix(3)) \(String(format: "%02d", m.year % 100))" }
    private static func weekdayName(_ d: Weekday) -> String {
        ["Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday"][d.rawValue - 1]
    }
}

/// A category bar with its share and direction: "34% · ↑12%".
private struct CategoryShareRow: View {
    let share: CategoryShare
    let max: Int64
    let color: Color
    var body: some View {
        let change = share.changePct.map { $0 > 0 ? "↑\($0)%" : ($0 < 0 ? "↓\(-$0)%" : "steady") }
        VStack(alignment: .leading, spacing: 4) {
            HStack(alignment: .firstTextBaseline) {
                Text("\(share.category.emoji) \(share.category.label)").font(.subheadline)
                Text(([("\(share.pct)%")] + [change].compactMap { $0 }).joined(separator: " · "))
                    .font(.caption).foregroundStyle(share.changePct.map { $0 >= 25 ? Brand.tertiary : ($0 <= -25 ? Brand.secondary : Brand.muted) } ?? Brand.muted)
                Spacer()
                Text(Amounts.format(share.totalPaise)).font(.subheadline.weight(.semibold)).monospacedDigit()
            }
            GeometryReader { geo in
                ZStack(alignment: .leading) {
                    Capsule().fill(Brand.surfaceHigh)
                    Capsule().fill(color).frame(width: max > 0 ? geo.size.width * CGFloat(Double(share.totalPaise) / Double(max)) : 0)
                }
            }.frame(height: 8)
        }.padding(.vertical, 4)
    }
}
