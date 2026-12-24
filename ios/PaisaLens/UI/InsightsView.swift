import SwiftUI
import Charts

struct InsightsView: View {
    @EnvironmentObject var model: AppModel
    @EnvironmentObject var repo: Repository
    @State private var showBudgets = false

    var body: some View {
        let views = repo.views
        let ins = Insights()
        let inMonth = views.filter { ins.monthOf($0.timestamp) == model.month }
        let weekday = ins.byWeekday(inMonth)
        let hours = ins.byHour(inMonth)
        let recurring = ins.recurring(views)
        let summary = ins.summary(views, model.month)
        let budgets = BudgetStatus.compute(budgets: repo.budgets, summary: summary)

        NavigationStack {
            VStack(spacing: 0) {
                BrandHeader()
                ScrollView {
                    VStack(alignment: .leading, spacing: 8) {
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
                            VStack(alignment: .leading, spacing: 4) {
                                HStack {
                                    Text(b.category.map { "\($0.emoji) \($0.label)" } ?? "Overall")
                                    Spacer()
                                    Text("\(Amounts.format(b.spentPaise)) / \(Amounts.format(b.limitPaise))").font(.caption).monospacedDigit()
                                }.font(.subheadline)
                                ProgressView(value: min(b.fraction, 1)).tint(b.level == 100 ? Brand.tertiary : (b.level == 80 ? Color.orange : Brand.teal))
                            }.padding(.vertical, 4)
                        }

                        SectionTitle("By day of week")
                        Chart(Weekday.allCases, id: \.rawValue) { d in
                            BarMark(x: .value("Day", d.short), y: .value("Spent", Double(weekday[d] ?? 0) / 100))
                                .foregroundStyle(d == .SAT || d == .SUN ? Brand.coral : Brand.teal).cornerRadius(5)
                        }
                        .chartYAxis { AxisMarks { v in AxisGridLine(); AxisValueLabel { if let x = v.as(Double.self) { Text(Amounts.short(Int64(x * 100))) } } } }
                        .frame(height: 150)

                        SectionTitle("By time of day")
                        let buckets: [(String, [Int])] = [("Morning", Array(5...11)), ("Afternoon", Array(12...16)), ("Evening", Array(17...21)), ("Night", Array(22...23) + Array(0...4))]
                        let values = buckets.map { ($0.0, $0.1.reduce(Int64(0)) { $0 + (hours[$1] ?? 0) }) }
                        let max = values.map(\.1).max() ?? 0
                        if max == 0 {
                            Text("Not enough timed payments yet. Statement rows and pasted messages without a time are left out.").font(.footnote).foregroundStyle(Brand.muted)
                        } else {
                            ForEach(values, id: \.0) { v in BarRow(label: v.0, value: v.1, max: max, color: Brand.series[2]) }
                        }

                        SectionTitle("Regular payments & subscriptions")
                        if recurring.isEmpty {
                            Text("None found yet. They show up after a payment repeats at a steady interval.").font(.footnote).foregroundStyle(Brand.muted)
                        }
                        ForEach(recurring) { r in
                            HStack {
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(r.merchant).font(.subheadline.weight(.medium))
                                    Text("\(every(r.intervalDays)) · seen \(r.occurrences)× · next around \(Fmt.short(r.nextExpected))").font(.caption).foregroundStyle(Brand.muted)
                                }
                                Spacer()
                                Text(Amounts.format(r.typicalPaise)).font(.subheadline.weight(.semibold)).monospacedDigit()
                            }.padding(.vertical, 4)
                        }
                    }
                    .padding(.horizontal, 16).padding(.bottom, 24)
                }
            }
            .background(Brand.background)
            .toolbar(.hidden, for: .navigationBar)
            .sheet(isPresented: $showBudgets) { NavigationStack { BudgetsView() } }
        }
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
