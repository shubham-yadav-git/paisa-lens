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
    @State private var password = ""
    @State private var needsPassword = false
    @State private var result: String?
    @State private var busy = false

    var isBackup: Bool { url.pathExtension.lowercased() == "plb" }

    var body: some View {
        NavigationStack {
            Form {
                Section { Label(url.lastPathComponent, systemImage: isBackup ? "lock.doc" : "doc.text") }
                if isBackup {
                    RestoreBackupSection(url: url) { dismiss() }
                } else {
                    Section {
                        TextField("Last 4 digits of the account (optional)", text: $last4).keyboardType(.numberPad)
                        if needsPassword {
                            SecureField("PDF password", text: $password)
                        }
                    } footer: {
                        Text(needsPassword ? "This PDF is password protected (banks often use your date of birth or customer ID). It's opened on this iPhone only."
                             : "The account number helps match statement rows with bank messages you already logged.")
                    }
                    if let result { Section { Text(result).font(.footnote) } }
                }
            }
            .navigationTitle(isBackup ? "Restore backup" : "Import statement").navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button(result == nil ? "Cancel" : "Done") { dismiss() } }
                if !isBackup && result == nil {
                    ToolbarItem(placement: .confirmationAction) {
                        Button("Import") {
                            switch model.importFile(url, accountLast4: last4.isEmpty ? nil : last4, password: needsPassword ? password : nil) {
                            case .message(let m): result = m; model.status = m
                            case .needsPassword:
                                if needsPassword { result = nil; model.status = "Wrong PDF password." }
                                needsPassword = true
                            case .backup: break
                            }
                        }
                    }
                }
            }
        }
    }
}

struct ShortcutGuideView: View {
    @Environment(\.dismiss) private var dismiss
    @Environment(\.openURL) private var openURL

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                Text("Capture bank SMS automatically").font(.title2.bold())
                Text("iPhone apps can't read your messages. But the Shortcuts app can pass a message to Paisa Lens the moment it arrives, on this iPhone, with no internet involved.")
                    .font(.subheadline).foregroundStyle(Brand.muted)

                step(1, "Open the Shortcuts app", "Tap the Automation tab at the bottom, then + (or New Automation).")
                step(2, "Choose Message", "Under \"When\", pick Message. Tap Message Contains and type debited. Leave Sender empty so it covers all your banks.")
                step(3, "Run Immediately", "Select Run Immediately (not Run After Confirmation) and turn off Notify When Run if you like. Tap Next.")
                step(4, "Add the Paisa Lens action", "Tap New Blank Automation, then Add Action. Search for Paisa Lens and pick Log bank message.")
                step(5, "Pass the message", "Tap the Message field in the action and choose Shortcut Input. Optional: tap the arrow, set Sender to Shortcut Input → Sender. Tap Done.")
                step(6, "Repeat for credits", "Make a second automation with Message Contains credited. Add more for spent or Rs if your bank uses other words. If one SMS triggers two automations, Paisa Lens counts it once.")

                Card(color: Brand.secondaryContainer) {
                    Label("What gets saved", systemImage: "lock.shield").font(.subheadline.weight(.semibold))
                    Text("The message is checked in memory first. OTPs, promotions, payment requests and messages from phone numbers are dropped without being saved. If your iPhone is locked, the message waits in a protected folder until you unlock.")
                        .font(.footnote)
                }
                Card {
                    Label("Check it works", systemImage: "checkmark.circle").font(.subheadline.weight(.semibold))
                    Text("In Shortcuts, run Log bank message by hand with this text:").font(.footnote)
                    Text("Sent Rs.1.00 From HDFC Bank A/C *1234 To TEST SHOP On 24/12/26 Ref 436512345678")
                        .font(.caption.monospaced()).textSelection(.enabled)
                    Text("It should say \"Spent ₹1 · Test Shop. Logged in Paisa Lens.\" Then open the entry and turn on Exclude from totals.").font(.footnote)
                }
                Card {
                    Label("Missed some?", systemImage: "arrow.clockwise").font(.subheadline.weight(.semibold))
                    Text("Messages that arrived before you set this up (or while the free-signing app had expired) can be copied from Messages and pasted in Transactions → + → Paste messages, or covered by importing a statement.")
                        .font(.footnote)
                }
                Button { if let u = URL(string: "shortcuts://") { openURL(u) } } label: {
                    Label("Open Shortcuts", systemImage: "arrow.up.forward.app").frame(maxWidth: .infinity)
                }.brandButton().controlSize(.large)
            }
            .padding(20)
        }
        .background(Brand.background)
        .navigationTitle("Shortcuts setup").navigationBarTitleDisplayMode(.inline)
        .toolbar { ToolbarItem(placement: .confirmationAction) { Button("Done") { dismiss() } } }
    }

    private func step(_ n: Int, _ title: String, _ body: String) -> some View {
        HStack(alignment: .top, spacing: 12) {
            Text("\(n)").font(.subheadline.bold()).foregroundStyle(.white)
                .frame(width: 28, height: 28).background(Brand.teal, in: Circle())
            VStack(alignment: .leading, spacing: 3) {
                Text(title).font(.subheadline.weight(.semibold))
                Text(body).font(.footnote).foregroundStyle(Brand.muted)
            }
        }
    }
}
