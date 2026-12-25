import SwiftUI
import Charts

struct OverviewView: View {
    @EnvironmentObject var model: AppModel
    @EnvironmentObject var repo: Repository
    @State private var showReview = false
    @State private var path = NavigationPath()

    var body: some View {
        let views = repo.views
        let ins = Insights()
        let summary = repo.cached("summary", model.month) { ins.summary(views, model.month) }
        let trend = repo.cached("trend", model.month) { ins.trend(views, end: model.month, months: 6) }
        let notes = repo.cached("insights", model.month) { ins.insights(views, now: model.month) }
        let overall = repo.budgets["ALL"]
        let overallStatus = BudgetStatus.compute(budgets: repo.budgets, summary: summary).first { $0.key == "ALL" }
        let reviews = repo.openReviews

        NavigationStack(path: $path) {
            VStack(spacing: 0) {
                BrandHeader()
                ScrollViewReader { proxy in
                ScrollView {
                    VStack(alignment: .leading, spacing: 10) {
                        MonthSwitcher()
                        if views.isEmpty {
                            EmptyState(title: "No transactions yet", message: "Connect bank SMS and email, paste a few bank messages or import a statement. Everything is read on this iPhone.") {
                                Button("Connect SMS & email") { model.showShortcutGuide = true }.brandButton()
                                Button("Add transactions") { model.tab = .transactions }.buttonStyle(.bordered)
                            }
                            if !repo.cardEvents.isEmpty { MoneySection() }
                        } else {
                            VStack(alignment: .leading, spacing: 6) {
                                NavigationLink(value: summary.spentFilter) {
                                    VStack(alignment: .leading, spacing: 6) {
                                        HStack {
                                            Text("Spent in \(model.month.monthName)").font(.subheadline.weight(.medium))
                                            Spacer()
                                            Image(systemName: "chevron.right").font(.caption.weight(.semibold)).opacity(0.6)
                                        }
                                        Text(Amounts.format(summary.netSpentPaise)).font(.system(size: 38, weight: .bold, design: .rounded)).monospacedDigit()
                                    }.contentShape(Rectangle())
                                }.buttonStyle(.plain)
                                if let limit = overall, let b = overallStatus {
                                    NavigationLink(value: b.filter) {
                                        VStack(alignment: .leading, spacing: 6) {
                                            let pct = min(Double(summary.netSpentPaise) / Double(limit), 1)
                                            ProgressView(value: pct).tint(pct >= 1 ? Brand.tertiary : Brand.teal)
                                            Text("\(Int(pct * 100))% of \(Amounts.format(limit)) budget").font(.caption)
                                        }.contentShape(Rectangle())
                                    }.buttonStyle(.plain)
                                }
                                NavigationLink(value: summary.countedFilter) {
                                    Text("\(summary.txnCount) transactions").font(.caption).foregroundStyle(Brand.onPrimaryContainer.opacity(0.7)).underline()
                                }.buttonStyle(.plain)
                            }
                            .padding(20).frame(maxWidth: .infinity, alignment: .leading)
                            .foregroundStyle(Brand.onPrimaryContainer)
                            .background(Brand.primaryContainer, in: RoundedRectangle(cornerRadius: 28, style: .continuous))

                            HStack(spacing: 10) {
                                NavigationLink(value: summary.incomeFilter) {
                                    StatTile(label: "Income", value: Amounts.format(summary.incomePaise), accent: Brand.secondary)
                                }.buttonStyle(.plain)
                                NavigationLink(value: summary.refundsFilter) {
                                    StatTile(label: "Refunds", value: Amounts.format(summary.refundsPaise), accent: Brand.primary)
                                }.buttonStyle(.plain)
                            }


                            NavigationLink(value: MoneyRoute.accounts) {
                                HStack(spacing: 12) {
                                    Image(systemName: "person.crop.rectangle.stack").foregroundStyle(Brand.primary)
                                    VStack(alignment: .leading, spacing: 2) {
                                        Text("My accounts").font(.subheadline.weight(.semibold))
                                        Text(repo.accountRows.isEmpty
                                             ? "Tell the app which accounts are yours, so transfers and card bills aren't counted as spending"
                                             : "Nicknames, types, linked cards, not mine, reconcile")
                                            .font(.caption).foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true)
                                    }
                                    Spacer(); Image(systemName: "chevron.right").foregroundStyle(.secondary)
                                }.padding(16).background(Brand.primary.opacity(0.08), in: RoundedRectangle(cornerRadius: 16))
                            }.buttonStyle(.plain)

                            // Duplicates: always available as a manual check, plus open questions.
                            HStack(spacing: 12) {
                                Image(systemName: "square.on.square").foregroundStyle(Brand.primary)
                                VStack(alignment: .leading, spacing: 2) {
                                    Text("Duplicates").font(.subheadline.weight(.semibold))
                                    Text(!reviews.isEmpty
                                         ? "\(reviews.count) possible duplicate\(reviews.count > 1 ? "s" : "") to check"
                                         : (model.scanResult ?? "Look for payments counted twice"))
                                        .font(.caption).foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true)
                                }
                                Spacer()
                                if !reviews.isEmpty {
                                    Button("Review") { showReview = true }
                                        .font(.caption.weight(.semibold)).buttonStyle(.borderedProminent).tint(Brand.primary)
                                }
                                Button("Check now") { model.checkForDuplicates() }
                                    .font(.caption.weight(.semibold)).buttonStyle(.bordered).tint(Brand.primary)
                            }
                            .padding(16)
                            .background((reviews.isEmpty ? Brand.primary.opacity(0.08) : Brand.tertiary.opacity(0.14)), in: RoundedRectangle(cornerRadius: 16))

                            MoneySection().id("money")


                            if !notes.isEmpty {
                                SectionTitle("What stands out")
                                ForEach(notes) { n in InsightRow(insight: n) }
                            }

                            if !summary.byCategory.isEmpty {
                                SectionTitle("Where it went")
                                let max = summary.byCategory.first?.1 ?? 1
                                ForEach(Array(summary.byCategory.prefix(8).enumerated()), id: \.offset) { i, e in
                                    NavigationLink(value: summary.categoryFilter(e.0)) {
                                        BarRow(label: "\(e.0.emoji) \(e.0.label)", value: e.1, max: max, color: Brand.series[i % Brand.series.count]).contentShape(Rectangle())
                                    }.buttonStyle(.plain)
                                }
                            }

                            SectionTitle("Last 6 months")
                            Chart(Array(trend.enumerated()), id: \.offset) { i, e in
                                BarMark(x: .value("Month", String(e.0.monthName.prefix(3))), y: .value("Spent", Double(e.1) / 100))
                                    .foregroundStyle(i == trend.count - 1 ? Brand.teal : Brand.mint)
                                    .cornerRadius(6)
                            }
                            .chartYAxis { AxisMarks { v in AxisGridLine(); AxisValueLabel { if let d = v.as(Double.self) { Text(Amounts.short(Int64(d * 100))) } } } }
                            .chartTap { label in
                                if let i = ChartPick.index(trend.map { String($0.0.monthName.prefix(3)) }, label) {
                                    path.append(ins.summary(views, trend[i].0).spentFilter)
                                }
                            }
                            .frame(height: 160)
                            Text("Tap a month to see its spending.").font(.caption2).foregroundStyle(Brand.muted)

                            if !summary.topMerchants.isEmpty {
                                SectionTitle("Top merchants")
                                ForEach(Array(summary.topMerchants.prefix(5).enumerated()), id: \.offset) { _, m in
                                    NavigationLink(value: summary.merchantFilter(m.0)) {
                                        HStack {
                                            Text(m.0).font(.subheadline)
                                            Spacer()
                                            Text(Amounts.format(m.1)).font(.subheadline.weight(.semibold)).monospacedDigit()
                                            Image(systemName: "chevron.right").font(.caption2).foregroundStyle(Brand.muted)
                                        }.padding(.vertical, 3).contentShape(Rectangle())
                                    }.buttonStyle(.plain)
                                }
                            }

                            if !summary.byAccount.isEmpty {
                                // By account display name (linked cards under their account), else channel.
                                SectionTitle("How you paid")
                                let max = summary.byAccount.first?.1 ?? 1
                                ForEach(Array(summary.byAccount.prefix(6).enumerated()), id: \.offset) { i, c in
                                    NavigationLink(value: summary.accountFilter(c.0)) {
                                        BarRow(label: c.0, value: c.1, max: max, color: Brand.series[(i + 4) % Brand.series.count]).contentShape(Rectangle())
                                    }.buttonStyle(.plain)
                                }
                            }
                        }
                    }
                    .padding(.horizontal, 16).padding(.bottom, 24)
                }
                .onAppear {
                    if model.demoScreen == "review" { model.demoScreen = nil; DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) { showReview = true } }
                    if model.demoScreen == "money" { model.demoScreen = nil; DispatchQueue.main.async { proxy.scrollTo("money", anchor: .top) } }
                    #if DEBUG
                    if let f = DemoDrill.filter(model.demoScreen, model: model) { model.demoScreen = nil; path.append(f) }
                    #endif
                }
                }
            }
            .background(Brand.background)
            .toolbar(.hidden, for: .navigationBar)
            .sheet(isPresented: $showReview) { NavigationStack { ReviewView() } }
            .moneyDestinations()
            .drillDestinations()
            .onAppear {
                if let s = model.demoScreen, !MoneyRoute.from(s).isEmpty { path = NavigationPath(MoneyRoute.from(s)); model.demoScreen = nil }
                #if DEBUG
                if let r = DemoData.reconRoutes(model.demoScreen, model: model) { path = NavigationPath(r); model.demoScreen = nil }
                #endif
            }
        }
    }
}

/// A "What stands out" line; opens the transactions behind it.
struct InsightRow: View {
    let insight: Insight
    var body: some View {
        NavigationLink(value: insight.filter) {
            HStack(alignment: .top, spacing: 12) {
                Text(insight.emoji).font(.title2)
                VStack(alignment: .leading, spacing: 2) {
                    Text(insight.title).font(.subheadline.weight(.semibold))
                    Text(insight.detail).font(.footnote).foregroundStyle(Brand.muted)
                }
                Spacer(minLength: 4)
                Image(systemName: "chevron.right").font(.caption2).foregroundStyle(Brand.muted).padding(.top, 4)
            }
            .padding(.vertical, 4).contentShape(Rectangle())
        }.buttonStyle(.plain)
    }
}

struct StatTile: View {
    let label: String, value: String, accent: Color
    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(label).font(.caption.weight(.medium)).foregroundStyle(Brand.muted)
            Text(value).font(.title3.bold()).foregroundStyle(accent).monospacedDigit().lineLimit(1).minimumScaleFactor(0.7)
        }
        .padding(14).frame(maxWidth: .infinity, alignment: .leading)
        .background(Brand.surface, in: RoundedRectangle(cornerRadius: 18, style: .continuous))
    }
}

extension Channel {
    var label: String {
        switch self { case .UPI: "UPI"; case .CARD: "Card"; case .NETBANKING: "Net banking"; case .ATM: "ATM"; case .WALLET: "Wallet"; case .OTHER: "Other" }
    }
}

extension Source {
    var label: String {
        switch self { case .SMS: "Bank SMS"; case .NOTIFICATION: "App notification"; case .STATEMENT: "Statement"; case .ORDER: "Order"; case .MANUAL: "Added by you" }
    }
    var icon: String {
        switch self { case .SMS: "message"; case .NOTIFICATION: "bell"; case .STATEMENT: "doc.text"; case .ORDER: "bag"; case .MANUAL: "pencil" }
    }
}
