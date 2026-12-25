import SwiftUI
import UniformTypeIdentifiers

struct TransactionsView: View {
    @EnvironmentObject var model: AppModel
    @EnvironmentObject var repo: Repository
    @State private var query = ""
    @State private var showPaste = false
    @State private var showManual = false
    @State private var showImporter = false
    @State private var importURL: URL?
    @State private var onlyThisMonth = true
    /// Transactions waiting for the delete confirmation.
    @State private var pendingDelete: [Int64]?
    @State private var editMode: EditMode = .inactive
    @State private var selection = Set<Int64>()
    @State private var path = NavigationPath()

    var body: some View {
        let all = repo.allTxns
        let ins = Insights()
        let q = query.trimmed.lowercased()
        let list = all.filter { t in
            (!onlyThisMonth || ins.monthOf(t.timestamp) == model.month) &&
                (q.isEmpty || t.displayName.lowercased().contains(q) || t.category.label.lowercased().contains(q) ||
                 (t.note?.lowercased().contains(q) ?? false) || Amounts.format(t.amountPaise).contains(q))
        }
        let days = list.orderedGroups { Matcher.dayOf($0.timestamp, .current) }

        NavigationStack(path: $path) {
            VStack(spacing: 0) {
                BrandHeader()
                HStack {
                    if onlyThisMonth { MonthSwitcher() } else { Text("All months").font(.subheadline.weight(.semibold)); Spacer() }
                    Menu {
                        Toggle("This month only", isOn: $onlyThisMonth)
                        Button { model.checkForDuplicates() } label: { Label("Check for duplicates", systemImage: "square.on.square") }
                    } label: { Image(systemName: "line.3.horizontal.decrease.circle").font(.title3) }
                    if !all.isEmpty {
                        Button(editMode.isEditing ? "Done" : "Select") {
                            withAnimation { editMode = editMode.isEditing ? .inactive : .active }
                            selection = []
                        }
                        .font(.subheadline.weight(.semibold))
                    }
                    if !editMode.isEditing { addMenu }
                }.padding(.horizontal, 16)
                HStack {
                    Image(systemName: "magnifyingglass").foregroundStyle(Brand.muted)
                    TextField("Search merchant, category, note", text: $query).textInputAutocapitalization(.never)
                    if !query.isEmpty { Button { query = "" } label: { Image(systemName: "xmark.circle.fill").foregroundStyle(Brand.muted) } }
                }
                .padding(10).background(Brand.surface, in: RoundedRectangle(cornerRadius: 12))
                .padding(.horizontal, 16).padding(.vertical, 6)
                Group {
                    // Selection only while editing, so a tap on a row always opens it otherwise.
                    if editMode.isEditing {
                        List(selection: $selection) { rows(all: all, days: days) }
                    } else {
                        List { rows(all: all, days: days) }
                    }
                }
                .listStyle(.plain)
                .environment(\.editMode, $editMode)
                if editMode.isEditing {
                    HStack {
                        Button(selection.count == list.count ? "Deselect all" : "Select all") {
                            selection = selection.count == list.count ? [] : Set(list.map(\.id))
                        }
                        Spacer()
                        Button(role: .destructive) { pendingDelete = Array(selection) } label: {
                            Label(selection.isEmpty ? "Delete" : "Delete \(selection.count)", systemImage: "trash").font(.subheadline.weight(.semibold))
                        }
                        .disabled(selection.isEmpty)
                    }
                    .padding(.horizontal, 16).padding(.vertical, 10)
                    .background(Brand.surface)
                }
            }
            .background(Brand.background)
            .toolbar(.hidden, for: .navigationBar)
            .drillDestinations()
            .moneyDestinations()
            .deleteTxnsAlert($pendingDelete) { ids in
                model.deleteTxns(ids)
                selection.subtract(ids)
                if editMode.isEditing { editMode = .inactive; selection = [] }
            }
            .onAppear { demoSetup(list) }
            .sheet(isPresented: $showPaste) { NavigationStack { PasteMessagesView() } }
            .sheet(isPresented: $showManual) { NavigationStack { ManualEntryView() } }
            .sheet(item: Binding(get: { importURL.map(IdentURL.init) }, set: { if $0 == nil { importURL = nil } })) { u in ImportFileSheet(url: u.url) }
            .fileImporter(isPresented: $showImporter, allowedContentTypes: [.commaSeparatedText, .tabSeparatedText, .plainText, .pdf, .text, UTType(filenameExtension: "mbox") ?? .data]) { r in
                guard case .success(let url) = r else { return }
                if url.pathExtension.lowercased() == "mbox" {
                    // Email exports need no account digits: import straight away.
                    switch model.importFile(url, accountLast4: nil) {
                    case .message(let m), .statement(let m, _): model.status = m
                    case .needsPassword, .backup: break
                    }
                } else { importURL = url }
            }
        }
    }

    @ViewBuilder
    private func rows(all: [TxnEntity], days: [(Int, [TxnEntity])]) -> some View {
        if all.isEmpty {
            EmptyState(title: "Nothing here yet", message: "Add bank SMS with Shortcuts or paste, import a statement, or add cash spends by hand.") {
                Button("Paste messages") { showPaste = true }.brandButton()
                Button("Import statement") { showImporter = true }.buttonStyle(.bordered)
            }.listRowBackground(Color.clear)
        }
        TxnDayRows(days: days, pendingDelete: $pendingDelete)
    }

    /// DEBUG -PLScreen select | deleteConfirm | deleted | txnDetail | whyMerged | whyTransfer | whyBill |
    /// dupFound | dupNone (screenshots of states that need gestures; add -whyExpanded YES).
    private func demoSetup(_ list: [TxnEntity]) {
        #if DEBUG
        guard let s = model.demoScreen, let first = list.first else { return }
        switch s {
        case "select": model.demoScreen = nil; editMode = .active; selection = Set(list.prefix(2).map(\.id))
        case "deleteConfirm": model.demoScreen = nil; pendingDelete = [first.id]
        case "deleted": model.demoScreen = nil; model.deleteTxns([first.id])
        case "txnDetail": model.demoScreen = nil; path = NavigationPath([first.id])
        case "whyMerged", "whyTransfer", "whyBill", "dupFound", "dupNone":
            if let id = DemoData.explainSubject(s, repo) {
                model.demoScreen = s.hasPrefix("dup") ? "dupSheet" : nil
                path = NavigationPath([id])
            }
        default: break
        }
        #endif
    }

    private var addMenu: some View {
        Menu {
            Button { showPaste = true } label: { Label("Paste messages", systemImage: "doc.on.clipboard") }
            Button { showImporter = true } label: { Label("Import statement (CSV / PDF)", systemImage: "doc.text") }
            Button { showImporter = true } label: { Label("Import old emails (Google Takeout .mbox)", systemImage: "envelope") }
            Button { showManual = true } label: { Label("Add cash / manual entry", systemImage: "banknote") }
            Divider()
            Button { model.showShortcutGuide = true } label: { Label("Connect SMS & email", systemImage: "bolt.badge.automatic") }
        } label: {
            Image(systemName: "plus.circle.fill").font(.title2).foregroundStyle(Brand.primary)
        }
        .accessibilityLabel("Add transactions")
    }
}

/// Day-grouped transaction rows (Transactions and drill-downs): tap opens the detail, swipe or
/// touch and hold to delete (`pendingDelete` drives the confirmation).
struct TxnDayRows: View {
    let days: [(Int, [TxnEntity])]
    @Binding var pendingDelete: [Int64]?

    var body: some View {
        ForEach(days, id: \.0) { _, txns in
            Section(Fmt.day(txns[0].timestamp)) {
                ForEach(txns) { t in
                    NavigationLink(value: t.id) { TxnRow(t: t) }
                        .swipeActions(edge: .trailing, allowsFullSwipe: false) {
                            // Not role: .destructive, which removes the row before the user confirms.
                            Button { pendingDelete = [t.id] } label: { Label("Delete", systemImage: "trash") }.tint(.red)
                        }
                        .contextMenu {
                            Button(role: .destructive) { pendingDelete = [t.id] } label: { Label("Delete", systemImage: "trash") }
                        }
                }
            }
        }
    }
}

struct TxnRow: View {
    let t: TxnEntity
    @EnvironmentObject var repo: Repository
    var body: some View {
        let notMine = repo.book.isNotMine(t.accountLast4)
        HStack(spacing: 12) {
            Text(t.category.emoji).font(.title3)
                .frame(width: 40, height: 40)
                .background(Brand.surface, in: Circle())
            VStack(alignment: .leading, spacing: 2) {
                Text(t.displayName).font(.subheadline.weight(.medium)).lineLimit(1)
                HStack(spacing: 4) {
                    Text(t.category.label)
                    if t.kind != .PAYMENT && t.kind.label != t.category.label { Text("· \(t.kind.label)") }
                    if t.excluded { Text("· excluded") }
                    if notMine { Text("· not mine") }
                    if repo.isAIRead(t.id) {
                        Text("AI").font(.caption2.weight(.bold)).padding(.horizontal, 4).padding(.vertical, 1)
                            .foregroundStyle(Brand.primary).background(Brand.primaryContainer, in: Capsule())
                            .accessibilityLabel("Read by on-device AI")
                    }
                }.font(.caption).foregroundStyle(Brand.muted).lineLimit(1)
            }
            Spacer()
            Text((t.direction == .CREDIT ? "+" : "") + Amounts.format(t.amountPaise))
                .font(.subheadline.weight(.semibold)).monospacedDigit()
                .foregroundStyle(t.direction == .CREDIT ? Brand.secondary : (t.kind == .FAILED || t.excluded || notMine ? Brand.muted : .primary))
                .strikethrough(t.kind == .FAILED)
        }.padding(.vertical, 2)
    }
}

extension Kind {
    var label: String {
        switch self {
        case .PAYMENT: "Payment"; case .REFUND: "Refund"; case .REVERSAL: "Reversal"; case .FAILED: "Failed"
        case .CASHBACK: "Cashback"; case .BILL_PAYMENT: "Bill payment"; case .WALLET_TOPUP: "Wallet top-up"; case .CASH_WITHDRAWAL: "Cash withdrawal"
        }
    }
}

struct TxnDetailView: View {
    let txnId: Int64
    @EnvironmentObject var repo: Repository
    @EnvironmentObject var model: AppModel
    @Environment(\.dismiss) private var dismiss
    @State private var note = ""
    @State private var pickCategory = false
    @State private var pendingDelete: [Int64]?
    @State private var shownRecord: RecordEntity?
    @State private var checkingDuplicates = false

    var body: some View {
        if let t = repo.txns[txnId] {
            List {
                Section {
                    VStack(alignment: .leading, spacing: 6) {
                        Text(t.displayName).font(.title2.bold())
                        Text((t.direction == .CREDIT ? "+" : "−") + Amounts.format(t.amountPaise)).font(.system(size: 34, weight: .bold, design: .rounded))
                            .foregroundStyle(t.direction == .CREDIT ? Brand.secondary : .primary)
                        Text(Fmt.dayTime(t.timestamp, timeKnown: t.timeKnown)).font(.subheadline).foregroundStyle(Brand.muted)
                    }.padding(.vertical, 6)
                }
                WhyThisSection(txnId: t.id, changeCategory: { pickCategory = true },
                               showRecord: { shownRecord = repo.records[$0] }, checkDuplicates: { checkingDuplicates = true })
                Section("Details") {
                    Button { pickCategory = true } label: {
                        LabeledContent("Category", value: "\(t.category.emoji) \(t.category.label)")
                    }.foregroundStyle(.primary)
                    LabeledContent("Type", value: t.kind.label)
                    LabeledContent("Paid via", value: t.channel.label)
                    if let a = t.accountLast4 {
                        let acct = repo.book.account(a)
                        NavigationLink(value: MoneyRoute.account(acct?.key ?? AccountKeys.key(a))) {
                            LabeledContent("Account", value: repo.book.fullName(a) ?? "•••• \(a)")
                        }
                    }
                    if let r = t.ref { LabeledContent("Reference", value: r) }
                    if repo.isAIRead(t.id) { Label("Read by on-device AI", systemImage: "sparkles").font(.footnote) }
                    if t.category == .TRANSFER { Text("🔁 Transfer between your own accounts: not counted as spending or income.").font(.footnote) }
                    if t.category == .CARD_BILL && !t.categoryLocked { Text("💳 Credit card bill payment: the purchases on the card already counted.").font(.footnote) }
                    if repo.book.isNotMine(t.accountLast4) { Text("👪 On an account marked not mine: listed, never counted.").font(.footnote) }
                    if let o = t.offsetOfId, let orig = repo.txns[o] { Text("↩️ Offsets \(orig.displayName) on \(Fmt.short(orig.timestamp)).").font(.footnote) }
                    Toggle("Exclude from totals", isOn: Binding(get: { t.excluded }, set: { repo.setExcluded(t.id, $0) })).tint(Brand.teal)
                }
                Section("Note") {
                    TextField("Add a note", text: $note, axis: .vertical)
                        .onSubmit { repo.setNote(t.id, note) }
                    if note != (t.note ?? "") { Button("Save note") { repo.setNote(t.id, note) } }
                }
                Section {
                    ForEach(repo.records(of: t.id)) { r in
                        RecordRow(record: r)
                        .swipeActions {
                            if repo.records(of: t.id).count > 1 { Button("Separate") { repo.unmerge(r.id) }.tint(Brand.coral) }
                        }
                    }
                } header: { Text("Seen in") } footer: {
                    Text(repo.records(of: t.id).count > 1 ? "These were matched as one payment. Swipe left on one to separate it." : "One source so far.")
                }
                Section {
                    Button(role: .destructive) { pendingDelete = [t.id] } label: {
                        Label("Delete transaction", systemImage: "trash")
                    }
                }
            }
            .navigationTitle("Transaction").navigationBarTitleDisplayMode(.inline)
            .onAppear {
                note = t.note ?? ""
                #if DEBUG
                if model.demoScreen == "dupSheet" { model.demoScreen = nil; DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) { checkingDuplicates = true } }
                #endif
            }
            .sheet(item: $shownRecord) { RecordSheet(record: $0) }
            .sheet(isPresented: $checkingDuplicates) { DuplicateCheckView(txnId: t.id, queue: model.aiPairs) }
            .sheet(isPresented: $pickCategory) { NavigationStack { CategoryPicker(txn: t) } }
            .deleteTxnsAlert($pendingDelete) { ids in model.deleteTxns(ids); dismiss() }
        } else {
            Text("This transaction was merged or removed.").foregroundStyle(Brand.muted)
        }
    }
}

struct CategoryPicker: View {
    let txn: TxnEntity
    @EnvironmentObject var repo: Repository
    @Environment(\.dismiss) private var dismiss
    @State private var applyAll = true

    var body: some View {
        List {
            if txn.counterparty != nil {
                Toggle("Apply to all from \(txn.displayName)", isOn: $applyAll).tint(Brand.teal)
            }
            ForEach(Category.allCases) { c in
                Button {
                    repo.setCategory(txn.id, c, applyToMerchant: applyAll && txn.counterparty != nil)
                    dismiss()
                } label: {
                    HStack { Text("\(c.emoji)  \(c.label)"); Spacer(); if c == txn.category { Image(systemName: "checkmark") } }
                }.foregroundStyle(.primary)
            }
        }
        .navigationTitle("Category").navigationBarTitleDisplayMode(.inline)
        .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } } }
    }
}

extension View {
    /// "Delete this transaction?" with Delete / Cancel; `ids` set means the alert is showing.
    func deleteTxnsAlert(_ ids: Binding<[Int64]?>, onDelete: @escaping ([Int64]) -> Void) -> some View {
        let n = ids.wrappedValue?.count ?? 1
        return alert(n == 1 ? "Delete this transaction?" : "Delete \(n) transactions?",
                     isPresented: Binding(get: { ids.wrappedValue != nil }, set: { if !$0 { ids.wrappedValue = nil } })) {
            Button("Delete", role: .destructive) { if let list = ids.wrappedValue { onDelete(list) }; ids.wrappedValue = nil }
            Button("Cancel", role: .cancel) { ids.wrappedValue = nil }
        } message: {
            Text(AppModel.DELETE_CONFIRM)
        }
    }
}
