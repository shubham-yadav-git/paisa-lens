import SwiftUI
import Charts

/// The transactions behind a number (docs/specs/drill-down.md): a header with the total (same
/// rule as the number tapped), breakdown chips, then the same day-grouped rows as Transactions.
struct DrillDownView: View {
    let filter: TxnFilter
    @EnvironmentObject var model: AppModel
    @EnvironmentObject var repo: Repository
    @State private var pendingDelete: [Int64]?
    @State private var narrower: TxnFilter?

    var body: some View {
        let list = repo.cached("drill", filter) { filter.apply(repo.views) }
        let total = filter.total(list)
        let days = repo.cached("drillDays", filter) {
            list.compactMap { repo.txns[$0.id] }.orderedGroups { Matcher.dayOf($0.timestamp, .current) }
        }
        let chips = repo.cached("drillChips", filter) { DrillBreakdown.chips(filter, list) }

        List {
            Section {
                VStack(alignment: .leading, spacing: 4) {
                    if !filter.subtitle.isEmpty {
                        Text(filter.subtitle).font(.caption.weight(.medium)).opacity(0.8)
                    }
                    Text(total.label).font(.subheadline.weight(.medium)).padding(.top, 2)
                    Text((total.label == DrillTotal.NET && total.paise > 0 ? "+" : "") + DrillBreakdown.format(total.paise, filter.basis))
                        .font(.system(size: 32, weight: .bold, design: .rounded)).monospacedDigit()
                        .lineLimit(1).minimumScaleFactor(0.6)
                    Text("\(total.count) transaction\(total.count == 1 ? "" : "s")").font(.caption).opacity(0.75)
                }
                .foregroundStyle(Brand.onPrimaryContainer)
                .listRowBackground(Brand.primaryContainer)
                .accessibilityElement(children: .combine)

                if chips.count > 1 {
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 8) {
                            ForEach(chips) { c in
                                Button { narrower = filter.narrowed(to: c.ids, title: c.label) } label: {
                                    VStack(alignment: .leading, spacing: 1) {
                                        Text(c.label).font(.caption.weight(.medium)).lineLimit(1)
                                        Text(DrillBreakdown.format(c.paise, filter.basis)).font(.caption2).monospacedDigit().foregroundStyle(Brand.muted)
                                    }
                                    .padding(.horizontal, 12).padding(.vertical, 6)
                                    .background(Brand.surface, in: Capsule())
                                    .overlay(Capsule().stroke(Brand.muted.opacity(0.3)))
                                }
                                .buttonStyle(.borderless).foregroundStyle(.primary)
                            }
                        }.padding(.vertical, 2)
                    }
                    .listRowInsets(EdgeInsets(top: 6, leading: 16, bottom: 6, trailing: 16))
                }
            }
            if list.isEmpty {
                Text("No transactions match.").foregroundStyle(Brand.muted)
            }
            TxnDayRows(days: days, pendingDelete: $pendingDelete)
        }
        .listStyle(.insetGrouped)
        .navigationTitle(filter.title).navigationBarTitleDisplayMode(.inline)
        .toolbar(.visible, for: .navigationBar)
        .navigationDestination(item: $narrower) { DrillDownView(filter: $0) }
        .deleteTxnsAlert($pendingDelete) { model.deleteTxns($0) }
    }
}

/// Small "by merchant" / "by category" breakdown of a drill-down.
enum DrillBreakdown {
    struct Chip: Identifiable, Equatable {
        let label: String
        let paise: Int64
        let ids: Set<Int64>
        var id: String { label }
    }

    /// Top 5 by amount: by merchant when the list is one category, else by category. Each chip's
    /// amount uses the parent's total rule over its own rows.
    static func chips(_ filter: TxnFilter, _ list: [TxnView]) -> [Chip] {
        let counted = list.filter(\.counts)
        let oneCategory = filter.category != nil || Set(counted.map(\.category)).count <= 1
        let groups: [(String, [TxnView])] = oneCategory
            ? counted.orderedGroups { Similarity.key($0.merchant) }.map { ($0.1[0].merchant, $0.1) }
            : counted.orderedGroups(by: \.category).map { ("\($0.0.emoji) \($0.0.label)", $0.1) }
        let chips = groups.map { name, rows in Chip(label: name, paise: filter.total(rows).paise, ids: Set(rows.map(\.id))) }
        return Array(chips.enumerated().sorted { a, b in
            abs(a.element.paise) != abs(b.element.paise) ? abs(a.element.paise) > abs(b.element.paise) : a.offset < b.offset
        }.map(\.element).prefix(5))
    }

    /// Net in/out lists show a sign; spending-style totals are plain amounts.
    static func format(_ paise: Int64, _ basis: TxnBasis) -> String {
        switch basis {
        case .counted, .all: return paise < 0 ? "−" + Amounts.format(-paise) : Amounts.format(paise)
        case .flow: return paise < 0 ? "−" + Amounts.format(-paise) : Amounts.format(paise)
        default: return Amounts.format(paise)
        }
    }
}

extension View {
    /// Drill-down and transaction-detail destinations, for stacks other than Transactions.
    func drillDestinations() -> some View {
        navigationDestination(for: TxnFilter.self) { DrillDownView(filter: $0) }
            .navigationDestination(for: Int64.self) { TxnDetailView(txnId: $0) }
    }

    /// Tap on a bar of a categorical-x chart: hands back the x label under the finger.
    func chartTap(_ onLabel: @escaping (String) -> Void) -> some View {
        chartOverlay { proxy in
            GeometryReader { geo in
                Rectangle().fill(.clear).contentShape(Rectangle())
                    .onTapGesture { loc in
                        guard let plot = proxy.plotFrame else { return }
                        let x = loc.x - geo[plot].origin.x
                        if let label: String = proxy.value(atX: x) { onLabel(label) }
                    }
            }
        }
    }
}

/// Maps a tapped chart label back to its element (labels are unique per chart).
enum ChartPick {
    static func index(_ labels: [String], _ label: String) -> Int? { labels.firstIndex(of: label) }
}
