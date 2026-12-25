import SwiftUI

struct PasteMessagesView: View {
    @EnvironmentObject var model: AppModel
    @Environment(\.dismiss) private var dismiss
    @State private var text = ""
    @State private var result: String?

    var body: some View {
        Form {
            Section {
                TextEditor(text: $text).frame(minHeight: 220).font(.footnote)
                    .overlay(alignment: .topLeading) {
                        if text.isEmpty {
                            Text("Paste one or many bank SMS here. Separate messages with a blank line, or put one per line.")
                                .font(.footnote).foregroundStyle(.secondary).padding(.top, 8).padding(.leading, 4).allowsHitTesting(false)
                        }
                    }
                Button { if let s = UIPasteboard.general.string { text += (text.isEmpty ? "" : "\n\n") + s } } label: {
                    Label("Paste from clipboard", systemImage: "doc.on.clipboard")
                }
            } footer: {
                Text("In Messages, long-press a bank SMS → Copy, then paste here. The date is taken from the message. Pasting the same message twice adds it once. OTPs and promotions are ignored.")
            }
            if let result { Section { Text(result).font(.footnote) } }
        }
        .navigationTitle("Paste messages").navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .cancellationAction) { Button("Close") { dismiss() } }
            ToolbarItem(placement: .confirmationAction) {
                Button("Add") { result = model.pasteMessages(text); text = "" }.disabled(text.trimmed.isEmpty)
            }
        }
    }
}

struct ManualEntryView: View {
    @EnvironmentObject var model: AppModel
    @EnvironmentObject var repo: Repository
    @Environment(\.dismiss) private var dismiss
    @State private var amount = ""
    @State private var who = ""
    @State private var direction = Direction.DEBIT
    @State private var date = Date()
    @State private var category: Category = .OTHER
    @State private var autoCategory = true
    @State private var note = ""

    var body: some View {
        Form {
            Section {
                Picker("", selection: $direction) { Text("Spent").tag(Direction.DEBIT); Text("Received").tag(Direction.CREDIT) }.pickerStyle(.segmented)
                HStack { Text("₹").font(.title2); TextField("Amount", text: $amount).keyboardType(.decimalPad).font(.title2) }
                TextField(direction == .DEBIT ? "Paid to (shop or person)" : "Received from", text: $who)
                DatePicker("When", selection: $date, in: ...Date())
            }
            Section {
                Toggle("Choose category automatically", isOn: $autoCategory).tint(Brand.teal)
                if !autoCategory {
                    Picker("Category", selection: $category) { ForEach(Category.allCases) { Text("\($0.emoji) \($0.label)").tag($0) } }
                }
                TextField("Note (optional)", text: $note)
            }
        }
        .navigationTitle("Add entry").navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } }
            ToolbarItem(placement: .confirmationAction) {
                Button("Save") {
                    guard let p = Amounts.toPaise(amount), p > 0 else { return }
                    repo.addManual(amountPaise: p, direction: direction, who: who, timestamp: Clock.ms(date),
                                   category: autoCategory ? nil : category, note: note)
                    model.status = "Added \(Amounts.format(p))"
                    dismiss()
                }.disabled((Amounts.toPaise(amount) ?? 0) <= 0)
            }
        }
    }
}

/// A statement (CSV/PDF) or backup file chosen in Files or handed over by the share sheet.
struct ImportFileSheet: View {
    let url: URL
    @EnvironmentObject var model: AppModel
    @Environment(\.dismiss) private var dismiss
    @State private var last4 = ""
    /// Key of the account picked; "" = "Other account…" (type the digits).
    @State private var accountKey = ""
    @State private var guessed = false
    @State private var password = ""
    @State private var needsPassword = false
    @State private var result: String?
    @State private var statementId: Int64?
    @State private var busy = false
    @State private var reportCopied = false

    var isBackup: Bool { url.pathExtension.lowercased() == "plb" }

    var body: some View {
        NavigationStack {
            Form {
                Section { Label(url.lastPathComponent, systemImage: isBackup ? "lock.doc" : "doc.text") }
                if isBackup {
                    RestoreBackupSection(url: url) { dismiss() }
                } else {
                    Section {
                        let choices = model.statementAccounts
                        if !choices.isEmpty {
                            Picker("Account", selection: $accountKey) {
                                ForEach(choices) { a in Text(a.displayName == a.shortName ? a.shortName : "\(a.displayName) ••\(a.last4)").tag(a.key) }
                                Text("Other account…").tag("")
                            }
                        }
                        if accountKey.isEmpty {
                            TextField("Last 4 digits of the account (optional)", text: $last4).keyboardType(.numberPad)
                        }
                        if needsPassword {
                            SecureField("PDF password", text: $password).onSubmit { preselect() }
                        }
                    } footer: {
                        Text(needsPassword ? "This PDF is password protected (banks often use your date of birth or customer ID). It's opened on this iPhone only."
                             : (guessed ? "Picked from the account number in the statement. " : "") + "The account helps match statement rows with bank messages you already logged.")
                    }
                    if let result {
                        Section {
                            Text(result).font(.footnote)
                            if let id = statementId, let req = model.reconRequest(statementId: id) {
                                NavigationLink(value: MoneyRoute.reconReport(req)) { Label("Reconcile", systemImage: "checkmark.seal") }
                            }
                        }
                        importIssueSections
                    }
                }
            }
            .navigationTitle(isBackup ? "Restore backup" : "Import statement").navigationBarTitleDisplayMode(.inline)
            .moneyDestinations()
            .drillDestinations()
            .onAppear { if !isBackup { preselect() } }
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button(result == nil ? "Cancel" : "Done") { dismiss() } }
                if !isBackup && result == nil {
                    ToolbarItem(placement: .confirmationAction) {
                        Button("Import") {
                            // A locked PDF: guess the account once the password is known.
                            if accountKey.isEmpty && last4.isEmpty && needsPassword && !password.isEmpty { preselect() }
                            let l4 = accountKey.isEmpty ? (last4.isEmpty ? nil : last4) : model.statementAccounts.first { $0.key == accountKey }?.last4
                            switch model.importFile(url, accountLast4: l4, password: needsPassword ? password : nil) {
                            case .message(let m): result = m; model.status = m
                            case .statement(let m, let id): result = m; statementId = id; model.status = m
                            case .needsPassword:
                                if needsPassword { result = nil; model.status = "Wrong PDF password." }
                                needsPassword = true
                                preselect()
                            case .backup: break
                            }
                        }
                    }
                }
            }
        }
    }

    /// What a PDF import left out, and the masked layout report to copy.
    @ViewBuilder private var importIssueSections: some View {
        if let issue = model.importIssue {
            if !issue.lines.isEmpty {
                Section("Lines left out") {
                    ForEach(Array(issue.lines.prefix(20).enumerated()), id: \.offset) { _, l in Text(l).font(.caption) }
                    if issue.lines.count > 20 { Text("and \(issue.lines.count - 20) more").font(.caption) }
                }
            }
            if let report = issue.layoutReport {
                Section {
                    Button {
                        UIPasteboard.general.string = report
                        reportCopied = true
                    } label: { Label(reportCopied ? "Copied" : "Copy layout report", systemImage: reportCopied ? "checkmark" : "doc.on.doc") }
                } footer: {
                    Text("To help fix this, send the copied report to the developer. Names are replaced by letters and every number by 9. It is only copied; nothing is sent.")
                }
            }
        }
    }

    /// Picks the account whose number the statement prints ("XXXXXXXX1234"), if it's one of yours.
    private func preselect() {
        guard result == nil, let a = model.statementAccountGuess(url, password: needsPassword ? password : nil) else { return }
        accountKey = a.key
        guessed = true
    }
}

struct ShortcutGuideView: View {
    @Environment(\.dismiss) private var dismiss
    @Environment(\.openURL) private var openURL
    @Environment(\.scenePhase) private var phase
    @State private var refresh = 0
    @State private var copied: Connections.Kind?

    private struct Item {
        let kind: Connections.Kind
        let title: String
        let icon: String
        let trigger: String
        let filter: String
        let action: String
        let copy: String?
    }

    private let items: [Item] = [
        Item(kind: .debited, title: "Bank SMS · money spent", icon: "arrow.up.right.circle",
             trigger: "Message", filter: "Message Contains → paste", action: "Log bank message", copy: "debited"),
        Item(kind: .credited, title: "Bank SMS · money received", icon: "arrow.down.left.circle",
             trigger: "Message", filter: "Message Contains → paste", action: "Log bank message", copy: "credited"),
        Item(kind: .spent, title: "Card spends (\u{201C}Spent Rs…\u{201D})", icon: "creditcard",
             trigger: "Message", filter: "Message Contains → paste", action: "Log bank message", copy: "spent"),
        Item(kind: .sent, title: "UPI sends (\u{201C}Sent Rs…\u{201D})", icon: "paperplane",
             trigger: "Message", filter: "Message Contains → paste", action: "Log bank message", copy: "sent"),
        Item(kind: .due, title: "Card bills (\u{201C}…is due\u{201D})", icon: "calendar.badge.clock",
             trigger: "Message", filter: "Message Contains → paste", action: "Log bank message", copy: "due"),
        Item(kind: .received, title: "Card payments (\u{201C}received payment\u{201D})", icon: "checkmark.seal",
             trigger: "Message", filter: "Message Contains → paste", action: "Log bank message", copy: "received"),
        Item(kind: .email, title: "Bank & order emails", icon: "envelope",
             trigger: "Email", filter: "Account → pick your mail account", action: "Log email", copy: nil),
    ]

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                Text("Connect your bank messages").font(.title2.bold())
                Text("Paisa Lens is ready. iOS only asks you to save each automation yourself, once. Tap a button, then follow the short path in Shortcuts. Nothing to type. Banks word their messages differently, so set up all six SMS rows; a message caught twice is counted once.")
                    .font(.subheadline).foregroundStyle(Brand.muted)

                ForEach(items, id: \.kind) { connectCard($0) }

                Card(color: Brand.secondaryContainer) {
                    Label("What gets saved", systemImage: "lock.shield").font(.subheadline.weight(.semibold))
                    Text("Each message or email is checked in memory on this iPhone. OTPs, promotions, newsletters and personal messages are dropped without being saved. Only a bank transaction, a credit-card bill or limit, or an order confirmation is kept. Nothing goes over the internet.")
                        .font(.footnote)
                }
                Card {
                    Label("Emails need Apple Mail", systemImage: "info.circle").font(.subheadline.weight(.semibold))
                    Text("The Email automation sees mail in Apple's Mail app. If you use the Gmail app, add the same Gmail account in Settings → Apps → Mail → Mail Accounts (you can turn off its notifications).")
                        .font(.footnote)
                }
                Card {
                    Label("Check it works", systemImage: "checkmark.circle").font(.subheadline.weight(.semibold))
                    Text("Each row turns green after its first message. To test now, run Log bank message in Shortcuts with:").font(.footnote)
                    Text("Sent Rs.1.00 From HDFC Bank A/C *1234 To TEST SHOP On 24/12/26 Ref 436512345678")
                        .font(.caption.monospaced()).textSelection(.enabled)
                    Text("Then open the entry and turn on Exclude from totals.").font(.footnote)
                }
                Card {
                    Label("Runs silently", systemImage: "bell.slash").font(.subheadline.weight(.semibold))
                    Text("In each automation, choose Run Immediately and turn off Notify When Run. Paisa Lens works in the background and doesn't open.")
                        .font(.footnote)
                }
                Card {
                    Label("Missed some?", systemImage: "arrow.clockwise").font(.subheadline.weight(.semibold))
                    Text("Older messages can be pasted in Transactions → + → Paste messages, or covered by importing a statement.")
                        .font(.footnote)
                }
            }
            .padding(20)
            .id(refresh)
        }
        .background(Brand.background)
        .navigationTitle("Connect").navigationBarTitleDisplayMode(.inline)
        .toolbar { ToolbarItem(placement: .confirmationAction) { Button("Done") { dismiss() } } }
        .onChange(of: phase) { _, p in if p == .active { refresh += 1; copied = nil } }
    }

    private func connectCard(_ it: Item) -> some View {
        let last = Connections.lastRun(it.kind)
        return Card {
            HStack(spacing: 10) {
                Image(systemName: it.icon).font(.title3).foregroundStyle(Brand.teal)
                Text(it.title).font(.subheadline.weight(.semibold))
                Spacer()
                if let last {
                    Label(last.formatted(.relative(presentation: .named)), systemImage: "checkmark.circle.fill")
                        .font(.caption.weight(.semibold)).foregroundStyle(.green)
                } else {
                    Text("Not connected").font(.caption).foregroundStyle(Brand.muted)
                }
            }
            Text(path(it)).font(.footnote).foregroundStyle(Brand.muted)
            Button {
                if let c = it.copy { UIPasteboard.general.string = c; copied = it.kind }
                if let u = URL(string: "shortcuts://") { openURL(u) }
            } label: {
                Label(it.copy.map { "Copy \u{201C}\($0)\u{201D} & open Shortcuts" } ?? "Open Shortcuts",
                      systemImage: "arrow.up.forward.app").frame(maxWidth: .infinity)
            }
            .brandButton(filled: last == nil).controlSize(.regular)
            if copied == it.kind { Text("Copied. Paste it at Message Contains.").font(.caption).foregroundStyle(Brand.teal) }
        }
    }

    private func path(_ it: Item) -> String {
        "Automation → + → \(it.trigger) → \(it.filter) → Run Immediately → Next → search Paisa Lens → \(it.action) → Done"
    }
}
