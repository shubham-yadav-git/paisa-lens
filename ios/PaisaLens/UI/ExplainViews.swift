import SwiftUI

// "Why this?" on a transaction's detail and its "Check for duplicates" sheet
// (docs/specs/explain-transaction.md). The words come from `Explain`; this only shows them.

/// The collapsed-by-default section. Lines are worked out only while it is open.
struct WhyThisSection: View {
    let txnId: Int64
    var changeCategory: () -> Void
    var showRecord: (Int64) -> Void
    var checkDuplicates: () -> Void
    @EnvironmentObject var repo: Repository
    @EnvironmentObject var model: AppModel
    @AppStorage("whyExpanded") private var expanded = false
    /// Never stored: gone with the screen, and dropped when the lines it was made from change.
    @State private var summary: (lines: [String], text: String)?
    @State private var summarising = false

    var body: some View {
        let lines = expanded ? repo.cached("explain", txnId) { Explain.transaction(txnId, repo) } : []
        Section {
            Button { withAnimation { expanded.toggle() } } label: {
                HStack {
                    Label("Why this?", systemImage: "questionmark.circle").font(.headline)
                    Spacer()
                    Image(systemName: "chevron.right").rotationEffect(.degrees(expanded ? 90 : 0))
                        .font(.footnote.weight(.semibold)).foregroundStyle(Brand.muted)
                }.contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityValue(expanded ? "Expanded" : "Collapsed")
            if expanded {
                if model.showsAIActions { summaryRow(lines) }
                ForEach(lines) { row($0) }
                Button(action: checkDuplicates) { Label("Check for duplicates", systemImage: "doc.on.doc") }
            }
        }
    }

    @ViewBuilder
    private func summaryRow(_ lines: [ExplainLine]) -> some View {
        if let s = summary, s.lines == lines.map(\.text) {
            VStack(alignment: .leading, spacing: 4) {
                Label("On-device AI", systemImage: "sparkles").font(.caption.weight(.semibold)).foregroundStyle(Brand.primary)
                Text(s.text).font(.subheadline).fixedSize(horizontal: false, vertical: true)
            }
            .padding(10).frame(maxWidth: .infinity, alignment: .leading)
            .background(Brand.primaryContainer.opacity(0.5), in: RoundedRectangle(cornerRadius: 10, style: .continuous))
        } else {
            Button {
                summarising = true
                Task {
                    // Failed or not trustworthy: nothing is shown.
                    let text = await ExplainSummary.make(lines, reader: model.aiReader)
                    if let text, model.aiEnabled { summary = (lines.map(\.text), text) }
                    summarising = false
                }
            } label: {
                HStack {
                    Label("Summarise", systemImage: "sparkles")
                    if summarising { ProgressView().controlSize(.small) }
                }
            }
            .disabled(summarising)
        }
    }

    @ViewBuilder
    private func row(_ line: ExplainLine) -> some View {
        switch line.action {
        case .raw(let id):
            Button { showRecord(id) } label: { label(line, "Show text") }.buttonStyle(.plain)
        case .changeCategory:
            Button(action: changeCategory) { label(line, "Change category") }.buttonStyle(.plain)
        case .openAccount(let key):
            NavigationLink(value: MoneyRoute.account(key)) { label(line, "Open account") }
        case .openTxn(let id):
            NavigationLink(value: id) { label(line, "Open transaction") }
        case .drill(let filter):
            NavigationLink(value: filter) { label(line, "See payments") }
        case .review(let id):
            VStack(alignment: .leading, spacing: 8) {
                label(line, nil)
                if let review = repo.reviews[id] { reviewActions(review) }
            }
        case nil:
            label(line, nil)
        }
    }

    private func label(_ line: ExplainLine, _ hint: String?) -> some View {
        HStack(alignment: .firstTextBaseline, spacing: 10) {
            Image(systemName: line.icon).font(.footnote).foregroundStyle(Brand.primary).frame(width: 20)
            VStack(alignment: .leading, spacing: 2) {
                Text(line.text).font(.subheadline).fixedSize(horizontal: false, vertical: true)
                if let hint { Text(hint).font(.caption2).foregroundStyle(Brand.primary) }
            }
            Spacer(minLength: 0)
        }
        .contentShape(Rectangle())
    }

    @ViewBuilder
    private func reviewActions(_ review: ReviewEntity) -> some View {
        let other = review.txnId == txnId ? review.otherTxnId : review.txnId
        HStack {
            if review.asTransfer {
                Button("Yes, a transfer") { repo.resolveReview(review.id, accept: true) }.brandButton()
                Button("No, keep both") { repo.resolveReview(review.id, accept: false) }.buttonStyle(.bordered)
            } else {
                // Keeps the transaction on screen, whichever side of the question it was.
                Button("Same payment") { model.combine(keep: txnId, other: other) }.brandButton()
                Button("Different") { model.keepSeparate(txnId, other) }.buttonStyle(.bordered)
            }
        }.font(.footnote)
    }
}

/// The raw text of one record, from a "where it came from" line.
struct RecordSheet: View {
    let record: RecordEntity
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            List { RecordRow(record: record) }
                .navigationTitle("Original text").navigationBarTitleDisplayMode(.inline)
                .toolbar { ToolbarItem(placement: .confirmationAction) { Button("Done") { dismiss() } } }
        }
        .presentationDetents([.medium, .large])
    }
}

struct RecordRow: View {
    let record: RecordEntity

    var body: some View {
        let p = record.p
        VStack(alignment: .leading, spacing: 4) {
            Label(p.source.label, systemImage: p.source.icon).font(.caption.weight(.semibold)).foregroundStyle(Brand.primary)
            Text(p.raw).font(.footnote).textSelection(.enabled)
            Text(Fmt.dayTime(p.timestamp, timeKnown: p.timeKnown) + (p.sender.isEmpty ? "" : " · \(p.sender)")).font(.caption2).foregroundStyle(Brand.muted)
        }
    }
}

struct DuplicateCheckView: View {
    let txnId: Int64
    @ObservedObject var queue: AIPairQueue
    @EnvironmentObject var repo: Repository
    @EnvironmentObject var model: AppModel
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        let check = repo.cached("duplicateCheck", txnId) { repo.checkDuplicates(txnId) }
        NavigationStack {
            List {
                if check.suspects.isEmpty {
                    Section {
                        Label(DuplicateCheck.NONE, systemImage: "checkmark.circle").font(.headline)
                        if check.ruledOut.isEmpty { Text(DuplicateCheck.NO_CANDIDATES).font(.subheadline).foregroundStyle(Brand.muted) }
                    }
                }
                ForEach(check.suspects) { s in suspect(s) }
                if !check.ruledOut.isEmpty {
                    Section(check.suspects.isEmpty ? "Closest payments, and why not" : "Also checked") {
                        ForEach(check.ruledOut.prefix(3)) { r in
                            Text(r.text).font(.footnote).fixedSize(horizontal: false, vertical: true)
                        }
                    }
                }
            }
            .navigationTitle("Check for duplicates").navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .confirmationAction) { Button("Done") { dismiss() } } }
            .task {
                // A second opinion on the undecided ones: a hint only.
                guard model.aiEnabled else { return }
                for s in check.suspects where !s.proven { await queue.ask(txnId, s.otherId, repo, reader: model.aiReader) }
            }
        }
    }

    @ViewBuilder
    private func suspect(_ s: DuplicateCheck.Suspect) -> some View {
        if let other = repo.txns[s.otherId] {
            Section {
                VStack(alignment: .leading, spacing: 4) {
                    if s.proven {
                        Label("Proven by balance", systemImage: "checkmark.seal.fill").font(.caption.weight(.bold)).foregroundStyle(Brand.primary)
                    }
                    TxnRow(t: other)
                    Text(Fmt.dayTime(other.timestamp, timeKnown: other.timeKnown)).font(.caption).foregroundStyle(Brand.muted)
                }
                evidence("For one payment", s.evidenceFor, "plus.circle")
                if !s.evidenceAgainst.isEmpty { evidence("Against", s.evidenceAgainst, "minus.circle") }
                if !s.proven, model.aiEnabled, let hint = queue.hint(txnId, s.otherId, repo)?.text {
                    Label(hint, systemImage: "sparkles").font(.caption.weight(.medium)).foregroundStyle(Brand.primary)
                        .fixedSize(horizontal: false, vertical: true)
                }
                HStack {
                    // The toast with Undo sits under the sheet, so the sheet closes.
                    Button("Same payment — combine") { model.combine(keep: txnId, other: s.otherId); dismiss() }.brandButton()
                    Spacer()
                    Button("Different payments") { model.keepSeparate(txnId, s.otherId) }.buttonStyle(.bordered)
                }
                .font(.footnote)
            } header: { Text("Possible duplicate") }
        }
    }

    private func evidence(_ title: String, _ lines: [String], _ icon: String) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(title).font(.caption.weight(.semibold)).foregroundStyle(Brand.muted)
            ForEach(lines, id: \.self) { l in
                HStack(alignment: .firstTextBaseline, spacing: 6) {
                    Image(systemName: icon).font(.caption2).foregroundStyle(Brand.muted)
                    Text(l).font(.footnote).fixedSize(horizontal: false, vertical: true)
                }
            }
        }
    }
}
