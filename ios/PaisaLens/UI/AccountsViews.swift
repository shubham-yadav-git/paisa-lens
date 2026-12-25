import SwiftUI

/// My accounts (docs/specs/my-accounts.md §1–2): every account the app has seen, grouped, and
/// the user's own names / UPI IDs.
struct MyAccountsView: View {
    @EnvironmentObject var model: AppModel
    @EnvironmentObject var repo: Repository
    @State private var showAdd = false
    @State private var newId = ""
    @State private var scrolledDemo = false

    var body: some View {
        let _ = repo.version
        let all = model.accounts
        let now = Clock.nowMs()
        ScrollViewReader { proxy in
            List {
                if all.isEmpty {
                    Text("No accounts yet. They appear here once bank messages or statements are added, or add one yourself.")
                        .font(.footnote).foregroundStyle(Brand.muted)
                }
                ForEach(AccountGroup.allCases) { g in
                    let list = all.filter { $0.group == g }
                    if !list.isEmpty {
                        Section {
                            ForEach(list) { a in
                                NavigationLink(value: MoneyRoute.account(a.key)) {
                                    AccountRowView(account: a, now: now, parent: a.linkedTo.flatMap { k in all.first { $0.key == k }?.displayName },
                                                   reconciled: repo.reconciled(a.key)?.throughDay)
                                }
                            }
                        } header: { Text(g.rawValue) } footer: {
                            if g == .notMine { Text("Listed under the account but left out of spending, income, insights, balances and net worth.") }
                        }
                    }
                }
                Section {
                    Button { showAdd = true } label: { Label("Add account", systemImage: "plus.circle") }
                } footer: {
                    Text("Accounts come from your bank messages, statements and card alerts. Tap one to name it, set its type, link a debit card or mark it not yours.")
                }
                YouSection(newId: $newId)
            }
            .onAppear {
                #if DEBUG
                // Overview clears demoScreen when it opens this screen, so read the launch argument.
                if model.isDemo && ProcessInfo.processInfo.arguments.contains("accountsYou") && !scrolledDemo { scrolledDemo = true; DispatchQueue.main.asyncAfter(deadline: .now() + 0.8) { proxy.scrollTo("you", anchor: .center) } }
                #endif
            }
        }
        .navigationTitle("My accounts").navigationBarTitleDisplayMode(.inline)
        .toolbar(.visible, for: .navigationBar)
        .toolbar { ToolbarItem(placement: .primaryAction) { Button { showAdd = true } label: { Image(systemName: "plus") }.accessibilityLabel("Add account") } }
        .sheet(isPresented: $showAdd) { NavigationStack { AddAccountView() } }
    }
}

struct AccountRowView: View {
    let account: Account
    let now: Int64
    /// Display name of the account a debit card is linked to.
    var parent: String? = nil
    /// Day of the account's "Reconciled ✓" mark.
    var reconciled: Int64? = nil

    var body: some View {
        let a = account
        HStack(spacing: 12) {
            Image(systemName: a.type.icon).foregroundStyle(a.mine ? Brand.primary : Brand.muted).frame(width: 26)
            VStack(alignment: .leading, spacing: 2) {
                Text(a.displayName).font(.subheadline.weight(.medium)).lineLimit(1)
                Text(subtitle(a)).font(.caption).foregroundStyle(Brand.muted).lineLimit(2)
                if let d = reconciled { Text("✓ reconciled to \(Fmt.epochDay(d))").font(.caption).foregroundStyle(Brand.secondary) }
            }
            Spacer(minLength: 4)
            if a.txnCount > 0 {
                Text("\(a.txnCount)").font(.caption.weight(.semibold)).monospacedDigit().foregroundStyle(Brand.muted)
                    .accessibilityLabel("\(a.txnCount) transactions")
            }
        }.padding(.vertical, 2)
    }

    private func subtitle(_ a: Account) -> String {
        var parts = [a.nickname == nil ? a.type.label : "\(a.type.label) · \(a.shortName)"]
        if let p = parent { parts.append("linked to \(p)") }
        if let t = a.lastSeen { parts.append("seen \(Fmt.short(t))") } else if a.manual { parts.append("added by you") }
        return parts.joined(separator: " · ")
    }
}

/// "You": the user's names as banks print them and their UPI IDs (self-transfer detection).
struct YouSection: View {
    @Binding var newId: String
    @EnvironmentObject var model: AppModel
    @EnvironmentObject var repo: Repository

    var body: some View {
        let ids = repo.selfIds.values.sorted { $0.kind != $1.kind ? $0.kind == .NAME : $0.value < $1.value }
        let suggestions = model.selfIdSuggestions
        Section {
            ForEach(ids) { id in
                HStack {
                    Image(systemName: id.kind == .VPA ? "at" : "person").foregroundStyle(Brand.primary).frame(width: 26)
                    Text(id.value).font(.subheadline)
                    Spacer()
                    Text(id.kind == .VPA ? "UPI ID" : "Name").font(.caption).foregroundStyle(Brand.muted)
                }
                .swipeActions { Button(role: .destructive) { model.removeSelfId(id) } label: { Label("Remove", systemImage: "trash") } }
                .contextMenu { Button(role: .destructive) { model.removeSelfId(id) } label: { Label("Remove", systemImage: "trash") } }
            }
            HStack {
                TextField("Name or UPI ID, e.g. S YADAV", text: $newId)
                    .textInputAutocapitalization(.characters).autocorrectionDisabled()
                    .onSubmit(add)
                Button("Add", action: add).disabled(newId.trimmed.isEmpty)
            }.id("you")
            ForEach(suggestions) { s in
                HStack {
                    VStack(alignment: .leading, spacing: 1) {
                        Text(s.value).font(.subheadline)
                        Text("Suggested: on both sides of a transfer between your accounts").font(.caption2).foregroundStyle(Brand.muted)
                    }
                    Spacer()
                    Button("Add") { model.addSelfId(s.value) }.font(.caption.weight(.semibold)).buttonStyle(.bordered).tint(Brand.primary)
                }
            }
        } header: { Text("You") } footer: {
            Text("Your names as banks print them and your UPI IDs. Money sent to or received from these is a transfer between your own accounts, not spending or income. Locked categories are left alone.")
        }
    }

    private func add() {
        guard !newId.trimmed.isEmpty else { return }
        model.addSelfId(newId)
        newId = ""
    }
}

/// Banks to pick from, plus the account's own when it isn't one of them.
enum BankChoices {
    static func list(including current: String?) -> [String] {
        var all = Array(Set(Banks.BY_CODE.values)).sorted()
        if let c = current, !c.isEmpty, c != "Account", c != "Other", !all.contains(c) { all.insert(c, at: 0) }
        return all + ["Other"]
    }
}

struct AccountEditorView: View {
    let key: String
    @EnvironmentObject var model: AppModel
    @EnvironmentObject var repo: Repository
    @Environment(\.dismiss) private var dismiss
    @State private var loaded = false
    @State private var nickname = ""
    @State private var type: AccountType = .SAVINGS
    @State private var bank = ""
    @State private var mine = true
    @State private var linkedTo: String? = nil
    @State private var confirmDelete = false

    var body: some View {
        let _ = repo.version
        let all = model.accounts
        if let a = all.first(where: { $0.key == key }) ?? (key.isEmpty ? all.first : nil) {
            let parents = all.filter { $0.key != a.key && $0.mine && $0.type.holdsMoney && $0.linkedTo == nil }
            Form {
                Section {
                    VStack(alignment: .leading, spacing: 2) {
                        Text(a.fullName).font(.headline)
                        Text("\(a.txnCount) transaction\(a.txnCount == 1 ? "" : "s")" + (a.lastSeen.map { " · last seen \(Fmt.short($0))" } ?? ""))
                            .font(.caption).foregroundStyle(Brand.muted)
                    }
                    NavigationLink(value: filter(a)) { Text("Transactions on this account").font(.subheadline) }
                    NavigationLink(value: MoneyRoute.reconcile(a.key)) {
                        HStack {
                            Text("Reconcile…").font(.subheadline)
                            Spacer()
                            if let rl = model.reconciledLabel(a.key) { Text(rl).font(.caption).foregroundStyle(Brand.secondary) }
                        }
                    }
                    if let d = repo.reconCleared[a.key] {
                        Text("Reconciliation through \(Fmt.epochDay(d)) cleared: a transaction on or before it changed.").font(.caption).foregroundStyle(Brand.muted)
                    }
                }
                Section {
                    LabeledContent("Nickname") {
                        TextField("e.g. Salary account", text: Binding(get: { nickname }, set: { nickname = String($0.prefix(AccountRow.NICKNAME_MAX)) }))
                            .multilineTextAlignment(.trailing)
                    }
                    Picker("Type", selection: $type) { ForEach(AccountType.allCases) { Text($0.label).tag($0) } }
                    Picker("Bank", selection: $bank) { ForEach(BankChoices.list(including: a.bank), id: \.self) { Text($0).tag($0) } }
                    if type == .DEBIT_CARD {
                        Picker("Linked to account", selection: $linkedTo) {
                            Text("None").tag(String?.none)
                            ForEach(parents) { p in Text(p.displayName).tag(Optional(p.key)) }
                        }
                    }
                } footer: {
                    if type == .DEBIT_CARD {
                        Text("A linked card's payments count under its bank account in Balances and account lists, and its messages match the account's statement rows.")
                    }
                }
                Section {
                    Picker("Whose", selection: $mine) {
                        Text("This is my account").tag(true)
                        Text("Not mine").tag(false)
                    }.pickerStyle(.inline).labelsHidden()
                } header: { Text("Whose account") } footer: {
                    Text("Not mine: a family member's account whose messages land on this iPhone. Its transactions stay listed here but aren't counted in spending, income, insights, budgets, balances or net worth. Nothing is deleted; switch back any time.")
                }
                if repo.canDeleteAccount(a.key) {
                    Section {
                        Button(role: .destructive) { confirmDelete = true } label: { Label("Delete account", systemImage: "trash") }
                    }
                }
            }
            .navigationTitle(a.displayName).navigationBarTitleDisplayMode(.inline)
            .toolbar(.visible, for: .navigationBar)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button("Save") { save(a); dismiss() }.disabled(!changed(a))
                }
            }
            .onAppear { if !loaded { load(a); loaded = true } }
            .alert("Delete this account?", isPresented: $confirmDelete) {
                Button("Delete", role: .destructive) { model.deleteAccount(a.key); dismiss() }
                Button("Cancel", role: .cancel) {}
            } message: { Text("Only accounts you added and that have no transactions can be deleted.") }
        } else {
            Text("Account not found").foregroundStyle(Brand.muted)
        }
    }

    private func filter(_ a: Account) -> TxnFilter {
        let members = repo.book.members(of: a.last4)
        var f = TxnFilter(title: a.displayName, subtitle: members.count > 1 ? "All transactions, linked cards included" : "All transactions")
        f.accounts = members.union([a.last4])
        return f
    }

    private func load(_ a: Account) {
        nickname = a.nickname ?? ""
        type = a.type
        bank = BankChoices.list(including: a.bank).contains(a.bank) ? a.bank : "Other"
        mine = a.mine
        linkedTo = a.linkedTo
    }

    private func newRow(_ a: Account) -> AccountRow {
        var r = model.row(for: a)
        r.nickname = nickname.trimmed.isEmpty ? nil : nickname.trimmed
        // A type or bank equal to the guess stays a guess.
        if type != a.type || r.type != nil { r.type = type }
        if bank != a.bank && bank != "Other" { r.bank = bank }
        r.mine = mine
        r.linkedTo = type == .DEBIT_CARD ? linkedTo : nil
        return r
    }

    private func changed(_ a: Account) -> Bool {
        nickname.trimmed != (a.nickname ?? "") || type != a.type || mine != a.mine || (type == .DEBIT_CARD ? linkedTo : nil) != a.linkedTo
            || (bank != a.bank && bank != "Other")
    }

    private func save(_ a: Account) { model.saveAccount(newRow(a)) }
}

/// "Add account": bank, last digits, type, nickname. Can be picked when importing a statement.
struct AddAccountView: View {
    @EnvironmentObject var model: AppModel
    @Environment(\.dismiss) private var dismiss
    @State private var bank = "HDFC"
    @State private var last4 = ""
    @State private var type: AccountType = .SAVINGS
    @State private var nickname = ""
    @State private var error: String?

    var body: some View {
        Form {
            Section {
                Picker("Bank", selection: $bank) { ForEach(BankChoices.list(including: nil), id: \.self) { Text($0).tag($0) } }
                TextField("Last digits of the account (3–6)", text: Binding(get: { last4 }, set: { last4 = String($0.filter(\.isNumber).prefix(6)) }))
                    .keyboardType(.numberPad)
                Picker("Type", selection: $type) { ForEach(AccountType.allCases) { Text($0.label).tag($0) } }
                TextField("Nickname (optional)", text: Binding(get: { nickname }, set: { nickname = String($0.prefix(AccountRow.NICKNAME_MAX)) }))
            } footer: {
                Text(error ?? "Added accounts can be picked when you import a statement.").foregroundStyle(error == nil ? Color.secondary : Brand.tertiary)
            }
        }
        .navigationTitle("Add account").navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } }
            ToolbarItem(placement: .confirmationAction) {
                Button("Add") {
                    if let e = model.addAccount(bank: bank == "Other" ? "" : bank, last4: last4, type: type, nickname: nickname) { error = e } else { dismiss() }
                }.disabled(!AccountKeys.validLast4(last4))
            }
        }
    }
}
