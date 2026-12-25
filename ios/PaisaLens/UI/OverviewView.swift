import SwiftUI
import Charts

struct OverviewView: View {
    @EnvironmentObject var model: AppModel
    @EnvironmentObject var repo: Repository
    @State private var showReview = false
    @State private var path: [MoneyRoute] = []

    var body: some View {
        let views = repo.views
        let ins = Insights()
        let summary = repo.cached("summary", model.month) { ins.summary(views, model.month) }
        let trend = repo.cached("trend", model.month) { ins.trend(views, end: model.month, months: 6) }
        let notes = repo.cached("insights", model.month) { ins.insights(views, now: model.month) }
        let overall = repo.budgets["ALL"]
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
                                Text("Spent in \(model.month.monthName)").font(.subheadline.weight(.medium))
                                Text(Amounts.format(summary.netSpentPaise)).font(.system(size: 38, weight: .bold, design: .rounded)).monospacedDigit()
                                if let limit = overall {
                                    let pct = min(Double(summary.netSpentPaise) / Double(limit), 1)
                                    ProgressView(value: pct).tint(pct >= 1 ? Brand.tertiary : Brand.teal)
                                    Text("\(Int(pct * 100))% of \(Amounts.format(limit)) budget").font(.caption)
                                }
                                Text("\(summary.txnCount) transactions").font(.caption).foregroundStyle(Brand.onPrimaryContainer.opacity(0.7))
                            }
                            .padding(20).frame(maxWidth: .infinity, alignment: .leading)
                            .foregroundStyle(Brand.onPrimaryContainer)
                            .background(Brand.primaryContainer, in: RoundedRectangle(cornerRadius: 28, style: .continuous))

                            HStack(spacing: 10) {
                                StatTile(label: "Income", value: Amounts.format(summary.incomePaise), accent: Brand.secondary)
                                StatTile(label: "Refunds", value: Amounts.format(summary.refundsPaise), accent: Brand.primary)
                            }

                            MoneySection().id("money")

                            if !reviews.isEmpty {
                                Button { showReview = true } label: {
                                    HStack {
                                        Image(systemName: "questionmark.circle")
                                        Text("\(reviews.count) possible duplicate\(reviews.count > 1 ? "s" : "") to check")
                                        Spacer(); Image(systemName: "chevron.right")
                                    }.padding(16).background(Brand.tertiary.opacity(0.14), in: RoundedRectangle(cornerRadius: 16))
                                }.buttonStyle(.plain)
                            }

                            if !notes.isEmpty {
                                SectionTitle("What stands out")
                                ForEach(notes) { n in
                                    HStack(alignment: .top, spacing: 12) {
                                        Text(n.emoji).font(.title2)
                                        VStack(alignment: .leading, spacing: 2) {
                                            Text(n.title).font(.subheadline.weight(.semibold))
                                            Text(n.detail).font(.footnote).foregroundStyle(Brand.muted)
                                        }
                                    }.padding(.vertical, 4)
                                }
                            }

                            if !summary.byCategory.isEmpty {
                                SectionTitle("Where it went")
                                let max = summary.byCategory.first?.1 ?? 1
                                ForEach(Array(summary.byCategory.prefix(8).enumerated()), id: \.offset) { i, e in
                                    BarRow(label: "\(e.0.emoji) \(e.0.label)", value: e.1, max: max, color: Brand.series[i % Brand.series.count])
                                }
                            }

                            SectionTitle("Last 6 months")
                            Chart(Array(trend.enumerated()), id: \.offset) { i, e in
                                BarMark(x: .value("Month", String(e.0.monthName.prefix(3))), y: .value("Spent", Double(e.1) / 100))
                                    .foregroundStyle(i == trend.count - 1 ? Brand.teal : Brand.mint)
                                    .cornerRadius(6)
                            }
                            .chartYAxis { AxisMarks { v in AxisGridLine(); AxisValueLabel { if let d = v.as(Double.self) { Text(Amounts.short(Int64(d * 100))) } } } }
                            .frame(height: 160)

                            if !summary.topMerchants.isEmpty {
                                SectionTitle("Top merchants")
                                ForEach(Array(summary.topMerchants.prefix(5).enumerated()), id: \.offset) { _, m in
                                    HStack {
                                        Text(m.0).font(.subheadline)
                                        Spacer()
                                        Text(Amounts.format(m.1)).font(.subheadline.weight(.semibold)).monospacedDigit()
                                    }.padding(.vertical, 3)
                                }
                            }

                            if !summary.byChannel.isEmpty {
                                SectionTitle("How you paid")
                                let max = summary.byChannel.first?.1 ?? 1
                                ForEach(Array(summary.byChannel.enumerated()), id: \.offset) { i, c in
                                    BarRow(label: c.0.label, value: c.1, max: max, color: Brand.series[(i + 4) % Brand.series.count])
                                }
                            }
                        }
                    }
                    .padding(.horizontal, 16).padding(.bottom, 24)
                }
                .onAppear {
                    if model.demoScreen == "money" { model.demoScreen = nil; DispatchQueue.main.async { proxy.scrollTo("money", anchor: .top) } }
                }
                }
            }
            .background(Brand.background)
            .toolbar(.hidden, for: .navigationBar)
            .sheet(isPresented: $showReview) { NavigationStack { ReviewView() } }
            .moneyDestinations()
            .onAppear {
                if let s = model.demoScreen, !MoneyRoute.from(s).isEmpty { path = MoneyRoute.from(s); model.demoScreen = nil }
            }
        }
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
