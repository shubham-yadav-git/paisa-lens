import SwiftUI

/// "Reconcile…" from My accounts or Balances: pick a statement or a month (default: last full month).
struct ReconcileSetupView: View {
    let accountKey: String
    @EnvironmentObject var model: AppModel
    @EnvironmentObject var repo: Repository

    var body: some View {
        let _ = repo.version
        let name = repo.book.accounts[accountKey]?.fullName ?? "Account ••\(AccountKeys.last4(accountKey))"
        let statements = repo.statementImports(for: accountKey)
        let last = YearMonth.of(Clock.nowMs(), repo.zone).minus(1)
        List {
            Section {
                VStack(alignment: .leading, spacing: 4) {
                    Text(name).font(.headline)
                    Text(model.reconciledLabel(accountKey) ?? "Not reconciled yet").font(.caption).foregroundStyle(Brand.muted)
                }
            } footer: {
                Text("Checks that what the app has matches the bank: balances add up, nothing is missing or doubled.")
            }
            if !statements.isEmpty {
                Section("Imported statements") {
                    ForEach(statements) { s in
                        if let req = model.reconRequest(statementId: s.id) {
                            NavigationLink(value: MoneyRoute.reconReport(req)) {
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(s.fileName).font(.subheadline).lineLimit(1)
                                    Text(ReconText.period(req.period) + " · \(s.rows) rows" + (s.skipped > 0 ? " · \(s.skipped) skipped" : ""))
                                        .font(.caption).foregroundStyle(Brand.muted)
                                }
                            }
                        }
                    }
                }
            }
            Section("A month") {
                ForEach(0..<6, id: \.self) { i in
                    let m = last.minus(i)
                    NavigationLink(value: MoneyRoute.reconReport(model.reconRequest(accountKey: accountKey, period: .month(m, zone: repo.zone)))) {
                        HStack {
                            Text(m.label).font(.subheadline)
                            if i == 0 { Text("last full month").font(.caption).foregroundStyle(Brand.muted) }
                        }
                    }
                }
                let cur = YearMonth.of(Clock.nowMs(), repo.zone)
                NavigationLink(value: MoneyRoute.reconReport(model.reconRequest(accountKey: accountKey, period: .month(cur, zone: repo.zone)))) {
                    HStack { Text(cur.label).font(.subheadline); Text("so far").font(.caption).foregroundStyle(Brand.muted) }
                }
            }
        }
        .navigationTitle("Reconcile").navigationBarTitleDisplayMode(.inline)
        .toolbar(.visible, for: .navigationBar)
    }
}

enum ReconText {
    static func period(_ p: ReconPeriod) -> String {
        p.fromDay == p.toDay ? Fmt.epochDay(p.fromDay) : "\(Fmt.epochDay(p.fromDay)) – \(Fmt.epochDay(p.toDay))"
    }
    static func signed(_ paise: Int64) -> String { (paise > 0 ? "+" : paise < 0 ? "−" : "") + Amounts.format(abs(paise)) }
}

/// The report (docs/specs/reconciliation.md): sections hidden when empty.
struct ReconcileReportView: View {
    let request: ReconRequest
    @EnvironmentObject var model: AppModel
    @EnvironmentObject var repo: Repository
    @State private var pendingDelete: [Int64]?
    @State private var addLine: IdentLine?

    struct IdentLine: Identifiable { let id = UUID(); let line: String; let statement: StatementImport }

    var body: some View {
        let _ = repo.version
        let r = model.reconReport(request)
        let name = repo.book.accounts[request.accountKey]?.displayName ?? "Account ••\(AccountKeys.last4(request.accountKey))"
        ScrollViewReader { proxy in
        List {
            Section {
                VStack(alignment: .leading, spacing: 4) {
                    Text(name).font(.headline)
                    Text(ReconText.period(r.period) + (r.statement.map { " · \($0.fileName)" } ?? "")).font(.caption).opacity(0.8)
                    Label(r.isClean ? "Everything matches" : "\(problemCount(r)) to check",
                          systemImage: r.isClean ? "checkmark.seal.fill" : "exclamationmark.triangle.fill")
                        .font(.subheadline.weight(.semibold)).padding(.top, 2)
                }
                .foregroundStyle(Brand.onPrimaryContainer)
                .listRowBackground(Brand.primaryContainer)
                if let d = repo.reconCleared[request.accountKey] {
                    HStack(alignment: .top) {
                        Image(systemName: "info.circle").foregroundStyle(Brand.muted)
                        Text("The mark through \(Fmt.epochDay(d)) was cleared: a transaction on or before it changed.").font(.caption)
                        Spacer()
                        Button("OK") { repo.dismissReconNote(request.accountKey) }.font(.caption).buttonStyle(.borderless)
                    }
                }
            }

            balanceSection(r)

            if !r.statementOnly.isEmpty {
                Section {
                    DisclosureGroup("\(r.statementOnly.count) transaction\(r.statementOnly.count == 1 ? "" : "s")") {
                        ForEach(r.statementOnly, id: \.self) { id in txnLink(id) }
                    }.font(.subheadline)
                } header: { Text("On the statement, not in the app before") } footer: {
                    Text("Added by the import: no bank message, notification or email had them. Alerts you may have missed.")
                }
            }

            if let missing = r.notOnStatement, !missing.isEmpty {
                Section {
                    ForEach(missing, id: \.self) { id in
                        HStack {
                            txnLink(id)
                            actions(id)
                        }
                        .swipeActions(edge: .trailing, allowsFullSwipe: false) {
                            Button { pendingDelete = [id] } label: { Label("Delete", systemImage: "trash") }.tint(.red)
                            Button { model.reconKeep(id) } label: { Label("Keep", systemImage: "checkmark") }.tint(Brand.teal)
                        }
                    }
                } header: { Text("In the app, not on the statement").id("missing") } footer: {
                    Text("Usually a duplicate, a payment on another account, one that failed or was reversed, or one still pending.")
                }
            }

            if !r.mismatches.isEmpty {
                Section("Amount or date mismatches") {
                    ForEach(r.mismatches, id: \.txnId) { m in
                        VStack(alignment: .leading, spacing: 2) {
                            txnLink(m.txnId)
                            Text(m.amountDiffers ? "Statement \(Amounts.format(m.statementPaise)) · message \(Amounts.format(m.otherPaise))"
                                 : "Statement and message dates \(m.dayDrift) days apart")
                                .font(.caption).foregroundStyle(Brand.tertiary)
                        }
                        .swipeActions { Button { model.reconKeep(m.txnId) } label: { Label("Keep", systemImage: "checkmark") }.tint(Brand.teal) }
                    }
                }
            }

            if !r.duplicateReviews.isEmpty {
                Section("Possible duplicates") {
                    ForEach(r.duplicateReviews, id: \.self) { rid in
                        if let rv = repo.reviews[rid], let a = repo.txns[rv.otherTxnId], let b = repo.txns[rv.txnId] {
                            VStack(alignment: .leading, spacing: 8) {
                                Text(rv.asTransfer ? "Transfer between your accounts?" : "Same payment?").font(.subheadline.weight(.semibold))
                                TxnRow(t: a); TxnRow(t: b)
                                HStack {
                                    Button(rv.asTransfer ? "Yes, a transfer" : "Yes, merge") { repo.resolveReview(rid, accept: true) }.brandButton()
                                    Button("No, keep both") { repo.resolveReview(rid, accept: false) }.buttonStyle(.bordered)
                                }.font(.caption)
                            }.padding(.vertical, 4)
                        }
                    }
                }
            }

            resultSection(r)
        }
        .onAppear {
            #if DEBUG
            // Screenshots: -PLReconScroll missing|result
            let args = ProcessInfo.processInfo.arguments
            if model.isDemo, let i = args.firstIndex(of: "-PLReconScroll"), i + 1 < args.count {
                let target = args[i + 1]
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.8) { proxy.scrollTo(target, anchor: .top) }
            }
            #endif
        }
        }
        .navigationTitle("Reconciliation").navigationBarTitleDisplayMode(.inline)
        .toolbar(.visible, for: .navigationBar)
        .deleteTxnsAlert($pendingDelete) { model.deleteTxns($0) }
        .sheet(item: $addLine) { l in NavigationStack { AddSkippedRowView(line: l.line, statement: l.statement) } }
    }

    private func problemCount(_ r: Reconcile.Report) -> Int {
        (r.balanceDifferencePaise != 0 ? 1 : 0) + (r.notOnStatement?.count ?? 0) + r.mismatches.count + r.duplicateReviews.count
    }

    @ViewBuilder private func txnLink(_ id: Int64) -> some View {
        if let t = repo.txns[id] {
            NavigationLink(value: id) {
                VStack(alignment: .leading, spacing: 1) {
                    TxnRow(t: t)
                    Text(Fmt.dayTime(t.timestamp, timeKnown: t.timeKnown)).font(.caption2).foregroundStyle(Brand.muted).padding(.leading, 52)
                }
            }
        }
    }

    private func actions(_ id: Int64) -> some View {
        Menu {
            Button(role: .destructive) { pendingDelete = [id] } label: { Label("Delete", systemImage: "trash") }
            Menu {
                ForEach(model.accounts.filter { $0.key != request.accountKey && $0.type != .CREDIT_CARD }) { a in
                    Button(a.displayName) { model.reconMove(id, to: a) }
                }
            } label: { Label("Move to account…", systemImage: "arrow.right.arrow.left") }
            Button { model.reconMarkFailed(id) } label: { Label("Mark as failed/reversed", systemImage: "xmark.circle") }
            Button { model.reconKeep(id) } label: { Label("Keep", systemImage: "checkmark") }
        } label: {
            Image(systemName: "ellipsis.circle").font(.title3).foregroundStyle(Brand.primary)
        }
        .buttonStyle(.borderless)
        .accessibilityLabel("Actions")
    }

    @ViewBuilder private func balanceSection(_ r: Reconcile.Report) -> some View {
        Section {
            if let c = r.statementCheck {
                line("Opening balance", Amounts.format(c.openingPaise))
                line("+ Credits", Amounts.format(c.creditsPaise))
                line("− Debits", Amounts.format(c.debitsPaise))
                line("Closing balance on the statement", Amounts.format(c.closingPaise))
                if c.differencePaise == 0 {
                    Label("Adds up: \(c.rows) rows", systemImage: "checkmark.circle.fill").font(.subheadline).foregroundStyle(Brand.secondary)
                } else {
                    Label("\(ReconText.signed(c.differencePaise)) difference: rows were skipped or misread", systemImage: "exclamationmark.triangle.fill")
                        .font(.subheadline.weight(.medium)).foregroundStyle(Brand.tertiary)
                    skippedRows(r)
                    acceptButton(r)
                }
            } else if let c = r.chainCheck {
                line("Balance \(Fmt.short(c.first.timestamp))", Amounts.format(c.first.balancePaise))
                line("Transactions between", ReconText.signed(c.creditsPaise - c.debitsPaise))
                line("Balance \(Fmt.short(c.last.timestamp))", Amounts.format(c.last.balancePaise))
                if c.differencePaise == 0 {
                    Label("Adds up: \(c.observations) balances from bank messages", systemImage: "checkmark.circle.fill").font(.subheadline).foregroundStyle(Brand.secondary)
                } else {
                    if let g = c.gap {
                        Label("\(Amounts.format(abs(g.differencePaise))) unaccounted between \(Fmt.short(g.from.timestamp)) and \(Fmt.short(g.to.timestamp))",
                              systemImage: "exclamationmark.triangle.fill")
                            .font(.subheadline.weight(.medium)).foregroundStyle(Brand.tertiary)
                        Text("Balance \(Amounts.format(g.from.balancePaise)) → \(Amounts.format(g.to.balancePaise)). Around it:").font(.caption).foregroundStyle(Brand.muted)
                        ForEach(g.txnIds, id: \.self) { id in txnLink(id) }
                    }
                    if c.gap?.differencePaise != c.differencePaise {
                        Text("\(ReconText.signed(c.differencePaise)) unaccounted over the period").font(.caption).foregroundStyle(Brand.tertiary)
                    }
                    acceptButton(r)
                }
            } else {
                Text(r.statement == nil ? "Not enough balances in bank messages for this period to check them. Import the bank's statement for a full check."
                     : "The statement shows no opening or closing balance to check.")
                    .font(.footnote).foregroundStyle(Brand.muted)
                if r.statement != nil && !r.skippedLines.isEmpty { skippedRows(r) }
            }
        } header: { Text("Balance check") }
    }

    @ViewBuilder private func skippedRows(_ r: Reconcile.Report) -> some View {
        if let s = r.statement, !r.skippedLines.isEmpty {
            Text("Rows the import couldn't read:").font(.caption).foregroundStyle(Brand.muted)
            ForEach(Array(r.skippedLines.enumerated()), id: \.offset) { _, l in
                HStack(alignment: .top) {
                    Text(l).font(.caption.monospaced()).lineLimit(3)
                    Spacer()
                    Button("Add manually") { addLine = IdentLine(line: l, statement: s) }
                        .font(.caption.weight(.semibold)).buttonStyle(.bordered).tint(Brand.primary)
                }
            }
        }
    }

    private func acceptButton(_ r: Reconcile.Report) -> some View {
        Button { model.acceptDifference(r) } label: {
            Label("Accept difference (add an adjustment)", systemImage: "plusminus.circle")
        }.font(.subheadline)
    }

    @ViewBuilder private func resultSection(_ r: Reconcile.Report) -> some View {
        let mark = repo.reconciled(request.accountKey)
        Section {
            if let m = mark, m.throughDay >= r.throughDay {
                Label("Reconciled ✓ through \(Fmt.epochDay(m.throughDay))", systemImage: "checkmark.seal.fill")
                    .font(.headline).foregroundStyle(Brand.secondary)
            } else if r.isClean {
                Button { model.markReconciled(r) } label: {
                    Label("Mark reconciled through \(Fmt.epochDay(r.throughDay))", systemImage: "checkmark.seal")
                }.brandButton()
            } else {
                Text("Fix or keep the items above to mark this period reconciled.").font(.footnote).foregroundStyle(Brand.muted)
            }
        } header: { Text("Result").id("result") } footer: {
            Text((r.keptCount > 0 ? "\(r.keptCount) kept as they are. " : "") + "A later change to a transaction on or before that day clears the mark.")
        }
    }

    private func line(_ k: String, _ v: String) -> some View {
        HStack { Text(k).font(.subheadline); Spacer(); Text(v).font(.subheadline.weight(.medium)).monospacedDigit() }
    }
}

/// "Add manually" for a statement row the import skipped: amount, direction and day, prefilled.
struct AddSkippedRowView: View {
    let line: String
    let statement: StatementImport
    @EnvironmentObject var model: AppModel
    @Environment(\.dismiss) private var dismiss
    @State private var amount = ""
    @State private var direction: Direction = .DEBIT
    @State private var date = Date()
    @State private var loaded = false

    var body: some View {
        Form {
            Section { Text(line).font(.caption.monospaced()) } header: { Text("Statement row") }
            Section {
                TextField("Amount", text: $amount).keyboardType(.decimalPad)
                Picker("Direction", selection: $direction) {
                    Text("Money out").tag(Direction.DEBIT)
                    Text("Money in").tag(Direction.CREDIT)
                }.pickerStyle(.segmented)
                DatePicker("Date", selection: $date, displayedComponents: .date)
            }
        }
        .navigationTitle("Add row").navigationBarTitleDisplayMode(.inline)
        .onAppear { if !loaded { prefill(); loaded = true } }
        .toolbar {
            ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } }
            ToolbarItem(placement: .confirmationAction) {
                Button("Add") {
                    guard let p = StatementImporter.money(amount), p > 0 else { return }
                    let o = model.addSkippedRow(line, statement: statement, amountPaise: abs(p), direction: direction,
                                                day: EpochDay.from(ms: Clock.ms(date), zone: .current))
                    model.status = o == .DUPLICATE ? "That row is already there" : "Row added"
                    dismiss()
                }.disabled((StatementImporter.money(amount) ?? 0) <= 0)
            }
        }
    }

    private func prefill() {
        let p = SkippedRowGuess.guess(line)
        if let a = p.amountPaise { amount = String(format: "%d.%02d", a / 100, a % 100) }
        direction = p.direction
        if let d = p.day { date = Clock.date(EpochDay.ms(d, hour: 12, zone: .current)) }
    }
}

/// Best guess at a skipped row's amount, direction and day (the user confirms).
enum SkippedRowGuess {
    private static let MONEY = Rx(#"(?<![\w.])(\d{1,3}(?:,\d{2,3})+\.\d{2}|\d+\.\d{2})(?![\w])"#)
    private static let CREDIT = Rx(#"\bcr\b|credit|deposit|received|refund"#, ignoreCase: true)

    static func guess(_ line: String) -> (amountPaise: Int64?, direction: Direction, day: Int64?) {
        let amount = MONEY.findAll(line).first.flatMap { StatementImporter.money($0.g(1)) }
        var day: Int64? = nil
        for tok in line.split(whereSeparator: { $0 == "," || $0 == " " }).prefix(3) {
            if let d = StatementImporter.parseDate(String(tok)) { day = EpochDay.of(year: d.year, month: d.month, day: d.day); break }
        }
        return (amount.map { abs($0) }, CREDIT.contains(line) ? .CREDIT : .DEBIT, day)
    }
}
