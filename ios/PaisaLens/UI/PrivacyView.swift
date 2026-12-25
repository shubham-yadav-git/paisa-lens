import SwiftUI
import UniformTypeIdentifiers

extension UTType {
    static let paisaBackup = UTType(exportedAs: "com.shubhamy.paisalens.backup", conformingTo: .data)
}

struct BackupDocument: FileDocument {
    static var readableContentTypes: [UTType] { [.paisaBackup, .data] }
    var data: Data
    init(data: Data) { self.data = data }
    init(configuration: ReadConfiguration) throws { data = configuration.file.regularFileContents ?? Data() }
    func fileWrapper(configuration: WriteConfiguration) throws -> FileWrapper { FileWrapper(regularFileWithContents: data) }
}

struct PrivacyView: View {
    @EnvironmentObject var model: AppModel
    @EnvironmentObject var repo: Repository
    @State private var askExportPass = false
    @State private var exportDoc: BackupDocument?
    @State private var showExporter = false
    @State private var showRestorePicker = false
    @State private var restoreURL: URL?
    @State private var confirmWipe = false
    @State private var showUnparsed = false
    @State private var showReview = false

    var body: some View {
        let counts = repo.countsBySource
        let spool = (try? Spool.default())?.pendingCount ?? 0
        NavigationStack {
            VStack(spacing: 0) {
                BrandHeader()
                ScrollViewReader { proxy in
                List {
                    Section {
                        VStack(alignment: .leading, spacing: 8) {
                            Label("This app has no internet access", systemImage: "wifi.slash").font(.headline)
                            Text("Paisa Lens contains no networking code and no third-party SDKs, so it can't upload, sync or phone home. No ads, no trackers, no analytics, no account.")
                                .font(.footnote)
                            Text("Check it: Settings → Privacy & Security → App Privacy Report shows no network activity for Paisa Lens.")
                                .font(.caption).foregroundStyle(Brand.onPrimaryContainer.opacity(0.75))
                        }
                        .foregroundStyle(Brand.onPrimaryContainer)
                        .listRowBackground(Brand.primaryContainer)
                    }

                    Section("Sources") {
                        Button { model.showShortcutGuide = true } label: {
                            row("bolt.badge.automatic", "Bank SMS & email via Shortcuts", "Automations hand new bank messages and order emails to the app. Tap to connect.")
                        }
                        row("doc.on.clipboard", "Pasted messages", "Only what you paste. Transactions → +")
                        row("doc.text", "Statements", "Only CSV / PDF files you pick or share to the app.")
                        if spool > 0 {
                            row("tray.and.arrow.down", "\(spool) message\(spool == 1 ? "" : "s") waiting", "Captured while the phone was locked; added on unlock.")
                        }
                    }

                    Section("Your accounts") {
                        NavigationLink(value: MoneyRoute.accounts) {
                            row("person.crop.rectangle.stack", "My accounts", "Name your accounts, set their type, link debit cards, mark family accounts as not yours, and add your names and UPI IDs.")
                        }
                    }

                    Section("What's stored on this iPhone") {
                        row("internaldrive", "\(repo.txns.count) transactions",
                            "From \(counts[.SMS] ?? 0) bank messages, \(counts[.STATEMENT] ?? 0) statement rows, \(counts[.MANUAL] ?? 0) manual entries, \(counts[.ORDER] ?? 0) orders")
                        row("lock.iphone", "iOS Data Protection", "File protection \"Complete\": unreadable while your iPhone is locked. Excluded from iCloud and computer backups.")
                        if !repo.openUnparsed.isEmpty {
                            Button { showUnparsed = true } label: {
                                row("questionmark.bubble", "\(repo.openUnparsed.count) skipped messages", "Looked like bank alerts but weren't understood. Not counted. Tap to see.")
                            }
                        }
                        Button { model.checkForDuplicates() } label: {
                            row("square.on.square", "Check for duplicates",
                                "Looks again for payments counted twice. Only ones the bank balance proves are merged; the rest you decide.")
                        }.id("duplicates")
                        if let found = model.scanResult {
                            HStack {
                                Label(found, systemImage: "checkmark.circle").font(.footnote.weight(.medium))
                                Spacer()
                                if !repo.openReviews.isEmpty {
                                    Button("Review") { showReview = true }.font(.caption.weight(.semibold)).buttonStyle(.bordered).tint(Brand.primary)
                                }
                            }
                        }
                        let hidden = model.hiddenCount(.all)
                        if hidden > 0 {
                            NavigationLink { HiddenListView(group: .all) } label: {
                                row("eye.slash", "\(hidden) hidden or dismissed", "Accounts, cards and bills you hid. Tap to show them again.")
                            }
                        }
                    }

                    Section {
                        let status = model.aiAvailability
                        row("sparkles", "On-device AI · \(status.label)",
                            "Runs on this iPhone with Apple Intelligence. Nothing is sent anywhere.")
                        if status.isAvailable {
                            Toggle(isOn: $model.aiEnabled) {
                                row("text.magnifyingglass", "Read skipped messages", "Offers to read messages the app couldn't understand, and hints on possible duplicates. You decide; it never adds or merges by itself.")
                            }.tint(Brand.teal)
                        }
                    } header: { Text("On-device AI").id("ai") }

                    Section("Reminders") {
                        Toggle(isOn: Binding(get: { model.billReminders }, set: { model.setBillReminders($0) })) {
                            row("bell.badge", "Bill reminders", "3 days and 1 day before a card bill is due, and the day before a regular payment of ₹100 or more. Local notifications, scheduled on this iPhone.")
                        }.tint(Brand.teal).id("reminders")
                    }

                    Section("Security") {
                        Toggle(isOn: Binding(get: { model.lockEnabled }, set: { model.setLock($0) })) {
                            row("faceid", "App lock", "Face ID or passcode. Locks again after 60 s in the background.")
                        }.tint(Brand.teal)
                    }

                    Section {
                        Button { askExportPass = true } label: { row("square.and.arrow.up", "Export encrypted backup", "AES-256-GCM with your passphrase. Save it in Files.") }
                        Button { showRestorePicker = true } label: { row("square.and.arrow.down", "Restore backup", "Replaces what's on this iPhone. Android backups work too.") }
                        Button(role: .destructive) { confirmWipe = true } label: { Label("Wipe all data", systemImage: "trash") }
                    } header: { Text("Your data, your files") }

                    Section("About") {
                        Text("Paisa Lens \(Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "") for iPhone · open source (MIT)").font(.footnote)
                        Text("No data is collected. The privacy policy is in the source repository (docs/privacy.html).").font(.footnote).foregroundStyle(Brand.muted)
                    }
                }
                .foregroundStyle(.primary)
                .onAppear {
                    if model.demoScreen == "reminders" { model.demoScreen = nil; DispatchQueue.main.async { proxy.scrollTo("reminders", anchor: .center) } }
                    if model.demoScreen == "ai" { model.demoScreen = nil; DispatchQueue.main.async { proxy.scrollTo("ai", anchor: .top) } }
                    if model.demoScreen == "scan" {
                        model.demoScreen = nil
                        model.checkForDuplicates()
                        DispatchQueue.main.async { proxy.scrollTo("duplicates", anchor: .center) }
                    }
                    if model.demoScreen == "skipped" { model.demoScreen = nil; showUnparsed = true }
                }
                }
            }
            .background(Brand.background)
            .toolbar(.hidden, for: .navigationBar)
            .moneyDestinations()
            .drillDestinations()
            .sheet(isPresented: $askExportPass) {
                PassphraseSheet(confirm: true) { pass in
                    do {
                        exportDoc = BackupDocument(data: try Backup.export(repo, passphrase: pass))
                        showExporter = true
                    } catch { model.status = "Backup failed: \(error.localizedDescription)" }
                }
            }
            .fileExporter(isPresented: $showExporter, document: exportDoc, contentType: .paisaBackup,
                          defaultFilename: "PaisaLens-backup-\(YearMonth.now()).plb") { r in
                if case .success = r { model.status = "Encrypted backup saved." }
                exportDoc = nil
            }
            .fileImporter(isPresented: $showRestorePicker, allowedContentTypes: [.paisaBackup, .data]) { r in
                if case .success(let u) = r { restoreURL = u }
            }
            .sheet(item: Binding(get: { restoreURL.map(IdentURL.init) }, set: { if $0 == nil { restoreURL = nil } })) { u in
                NavigationStack { Form { RestoreBackupSection(url: u.url) { restoreURL = nil } }.navigationTitle("Restore backup") }
            }
            .sheet(isPresented: $showReview) { NavigationStack { ReviewView() } }
            .sheet(isPresented: $showUnparsed) { NavigationStack { UnparsedView(queue: model.aiQueue) } }
            .alert("Wipe all data?", isPresented: $confirmWipe) {
                Button("Wipe", role: .destructive) { model.wipeAll() }
                Button("Cancel", role: .cancel) {}
            } message: {
                Text("Every transaction, card alert, rule and budget on this iPhone is deleted. This can't be undone unless you have a backup file.")
            }
        }
    }

    private func row(_ icon: String, _ title: String, _ sub: String) -> some View {
        HStack(alignment: .top, spacing: 14) {
            Image(systemName: icon).foregroundStyle(Brand.primary).frame(width: 24)
            VStack(alignment: .leading, spacing: 2) {
                Text(title).font(.subheadline.weight(.medium))
                Text(sub).font(.caption).foregroundStyle(Brand.muted)
            }
        }.padding(.vertical, 2)
    }
}

struct RestoreBackupSection: View {
    let url: URL
    var done: () -> Void
    @EnvironmentObject var model: AppModel
    @EnvironmentObject var repo: Repository
    @State private var pass = ""
    @State private var error: String?

    var body: some View {
        Section {
            SecureField("Backup passphrase", text: $pass)
            Button("Restore and replace current data", role: .destructive) {
                let scoped = url.startAccessingSecurityScopedResource()
                defer {
                    if scoped { url.stopAccessingSecurityScopedResource() }
                }
                do {
                    let data = try Data(contentsOf: url)
                    try Backup.restore(data, passphrase: pass, into: repo)
                    model.aiQueue.reset()
                    model.aiPairs.reset()
                    model.scanResult = nil
                    if url.path.contains("/Documents/Inbox/") { try? FileManager.default.removeItem(at: url) }
                    model.undo = nil
                    model.status = "Backup restored: \(repo.txns.count) transactions."
                    done()
                } catch { self.error = (error as? LocalizedError)?.errorDescription ?? "Couldn't read that file." }
            }.disabled(pass.count < 8)
        } footer: {
            Text(error ?? "Everything on this iPhone is replaced with the backup's contents.").foregroundStyle(error == nil ? Color.secondary : Brand.tertiary)
        }
    }
}

struct PassphraseSheet: View {
    let confirm: Bool
    let onOK: (String) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var p1 = ""
    @State private var p2 = ""

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    SecureField("Passphrase", text: $p1)
                    if confirm { SecureField("Repeat", text: $p2) }
                } footer: { Text("At least 8 characters. There's no way to recover it if you forget.") }
            }
            .navigationTitle("Choose a passphrase").navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    Button("OK") { let p = p1; dismiss(); DispatchQueue.main.asyncAfter(deadline: .now() + 0.4) { onOK(p) } }
                        .disabled(p1.count < 8 || (confirm && p1 != p2))
                }
            }
        }
        .presentationDetents([.medium])
    }
}

struct ReviewView: View {
    @EnvironmentObject var repo: Repository
    @EnvironmentObject var model: AppModel
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        ReviewList(queue: model.aiPairs)
            .navigationTitle("Review").navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .confirmationAction) { Button("Done") { dismiss() } } }
            .onAppear { model.judgePairs() }
    }
}

private struct ReviewList: View {
    @ObservedObject var queue: AIPairQueue
    @EnvironmentObject var repo: Repository

    var body: some View {
        // Likely-same first once the on-device AI has looked.
        let reviews = AIPairHint.order(repo.openReviews) { queue.hint($0, repo) }
        List {
            if reviews.isEmpty { Text("All checked.").foregroundStyle(Brand.muted) }
            if queue.isRunning {
                HStack {
                    ProgressView().controlSize(.small)
                    Text("On-device AI is looking…").font(.caption).foregroundStyle(Brand.muted)
                    Spacer()
                    Button("Cancel") { queue.cancel() }.font(.caption).buttonStyle(.borderless)
                }
            }
            ForEach(reviews) { r in ReviewCard(review: r, queue: queue) }
        }
    }
}

/// One "Same payment?" question, with the AI's hint when it has one.
struct ReviewCard: View {
    let review: ReviewEntity
    @ObservedObject var queue: AIPairQueue
    @EnvironmentObject var repo: Repository

    var body: some View {
        if let a = repo.txns[review.otherTxnId], let b = repo.txns[review.txnId] {
            VStack(alignment: .leading, spacing: 8) {
                Text(review.asTransfer ? "Transfer between your accounts?" : "Same payment?").font(.headline)
                TxnRow(t: a); TxnRow(t: b)
                Text("\(Fmt.dayTime(a.timestamp, timeKnown: a.timeKnown)) and \(Fmt.dayTime(b.timestamp, timeKnown: b.timeKnown))")
                    .font(.caption).foregroundStyle(Brand.muted)
                if let hint = queue.hint(review, repo)?.text {
                    Label(hint, systemImage: "sparkles").font(.caption.weight(.medium)).foregroundStyle(Brand.primary)
                        .fixedSize(horizontal: false, vertical: true)
                        .padding(8).frame(maxWidth: .infinity, alignment: .leading)
                        .background(Brand.primaryContainer.opacity(0.5), in: RoundedRectangle(cornerRadius: 10, style: .continuous))
                }
                HStack {
                    Button(review.asTransfer ? "Yes, a transfer" : "Yes, merge") { repo.resolveReview(review.id, accept: true) }.brandButton()
                    Button("No, keep both") { repo.resolveReview(review.id, accept: false) }.buttonStyle(.bordered)
                }
            }.padding(.vertical, 6)
        }
    }
}

struct UnparsedView: View {
    @EnvironmentObject var repo: Repository
    @EnvironmentObject var model: AppModel
    @ObservedObject var queue: AIReadQueue
    @Environment(\.dismiss) private var dismiss
    @State private var editing: AIEditTarget?

    struct AIEditTarget: Identifiable { let id: Int64; let unparsed: UnparsedEntity; let start: ParsedRecord? }

    var body: some View {
        let ai = model.showsAIActions
        let list = repo.openUnparsed
        List {
            if ai && !list.isEmpty {
                Section {
                    if let p = queue.progress {
                        HStack {
                            ProgressView(value: Double(p.done), total: Double(max(p.total, 1))).tint(Brand.teal)
                            Text("\(p.done) of \(p.total)").font(.caption.monospacedDigit()).foregroundStyle(Brand.muted)
                            Button("Cancel") { queue.cancel() }.font(.caption).buttonStyle(.borderless)
                        }
                    } else {
                        Button { queue.readAll(list, reader: model.aiReader, zone: repo.zone) } label: {
                            Label("Read all with AI", systemImage: "sparkles")
                        }.disabled(queue.isRunning)
                    }
                } footer: { Text("On-device AI reads them on this iPhone, one at a time. Nothing is added until you tap Add.") }
            }
            Section {
                ForEach(list) { u in
                    VStack(alignment: .leading, spacing: 6) {
                        Text(u.body).font(.footnote).textSelection(.enabled)
                        Text("\(u.sender) · \(Fmt.dayTime(u.timestamp, timeKnown: true))").font(.caption2).foregroundStyle(Brand.muted)
                        if ai { aiRow(u) }
                    }
                    .padding(.vertical, 2)
                    .swipeActions { Button("Dismiss") { model.notATransaction(u.id) } }
                }
            } footer: { Text("These looked like bank alerts but no format matched, so nothing was counted. You can add them by hand.") }
        }
        .navigationTitle("Skipped messages").navigationBarTitleDisplayMode(.inline)
        .toolbar { ToolbarItem(placement: .confirmationAction) { Button("Done") { dismiss() } } }
        .sheet(item: $editing) { t in NavigationStack { AIEditView(unparsed: t.unparsed, start: t.start) } }
        .onAppear {
            #if DEBUG
            if model.isDemo && ProcessInfo.processInfo.arguments.contains("-PLAIReadAll") && ai && queue.results.isEmpty {
                queue.readAll(list, reader: model.aiReader, zone: repo.zone)
            }
            #endif
        }
    }

    @ViewBuilder private func aiRow(_ u: UnparsedEntity) -> some View {
        switch queue.results[u.id] {
        case nil:
            Button { queue.read(u, reader: model.aiReader, zone: repo.zone) } label: {
                Label("Read with on-device AI", systemImage: "sparkles").font(.caption.weight(.semibold))
            }.buttonStyle(.bordered).tint(Brand.primary).disabled(queue.isRunning)
        case .reading?:
            HStack(spacing: 6) { ProgressView().controlSize(.small); Text("Reading…").font(.caption).foregroundStyle(Brand.muted) }
        case .ready(let r)?:
            VStack(alignment: .leading, spacing: 6) {
                Label(AIValidation.preview(r, book: repo.book), systemImage: "sparkles").font(.subheadline.weight(.medium))
                HStack {
                    Button("Add") { model.addAIRead(r, unparsedId: u.id) }.brandButton()
                    Button("Not a transaction") { model.notATransaction(u.id) }.buttonStyle(.bordered)
                    Button("Edit") { editing = AIEditTarget(id: u.id, unparsed: u, start: r) }.buttonStyle(.bordered)
                }.font(.caption)
            }
            .padding(10).background(Brand.primaryContainer.opacity(0.5), in: RoundedRectangle(cornerRadius: 12, style: .continuous))
        case .rejected(let why)?:
            VStack(alignment: .leading, spacing: 6) {
                Label("AI couldn't read it safely: \(why.message.lowercased())", systemImage: "exclamationmark.circle").font(.caption).foregroundStyle(Brand.tertiary)
                    .fixedSize(horizontal: false, vertical: true)
                HStack {
                    Button("Not a transaction") { model.notATransaction(u.id) }.buttonStyle(.bordered)
                    Button("Edit") { editing = AIEditTarget(id: u.id, unparsed: u, start: nil) }.buttonStyle(.bordered)
                }.font(.caption)
            }
        case .failed?:
            HStack {
                Text("The model gave no answer.").font(.caption).foregroundStyle(Brand.muted)
                Button("Edit") { editing = AIEditTarget(id: u.id, unparsed: u, start: nil) }.font(.caption).buttonStyle(.bordered)
            }
        }
    }
}

/// "Edit" on an AI reading (or a fresh one): the user's values, kept as the same message (hash).
struct AIEditView: View {
    let unparsed: UnparsedEntity
    let start: ParsedRecord?
    @EnvironmentObject var model: AppModel
    @Environment(\.dismiss) private var dismiss
    @State private var amount = ""
    @State private var direction: Direction = .DEBIT
    @State private var merchant = ""
    @State private var last4 = ""
    @State private var date = Date()
    @State private var loaded = false

    var body: some View {
        Form {
            Section { Text(unparsed.body).font(.footnote) } header: { Text("Message") }
            Section {
                TextField("Amount", text: $amount).keyboardType(.decimalPad)
                Picker("Direction", selection: $direction) {
                    Text("Money out").tag(Direction.DEBIT)
                    Text("Money in").tag(Direction.CREDIT)
                }.pickerStyle(.segmented)
                TextField("Paid to / received from", text: $merchant)
                TextField("Account last digits (optional)", text: Binding(get: { last4 }, set: { last4 = String($0.filter(\.isNumber).prefix(6)) }))
                    .keyboardType(.numberPad)
                DatePicker("Date", selection: $date)
            }
        }
        .navigationTitle("Edit").navigationBarTitleDisplayMode(.inline)
        .onAppear {
            guard !loaded else { return }
            loaded = true
            if let r = start {
                amount = String(format: "%d.%02d", r.amountPaise / 100, r.amountPaise % 100)
                direction = r.direction; merchant = r.counterparty ?? ""; last4 = r.accountLast4 ?? ""; date = Clock.date(r.timestamp)
            } else { date = Clock.date(unparsed.timestamp) }
        }
        .toolbar {
            ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } }
            ToolbarItem(placement: .confirmationAction) {
                Button("Add") {
                    guard let p = StatementImporter.money(amount).map(abs), p > 0 else { return }
                    // The text's own ref / balance, so it still merges with an alert already captured.
                    var r = start ?? ParsedRecord(source: .SMS, sender: unparsed.sender, timestamp: unparsed.timestamp, amountPaise: p,
                                                  direction: direction, ref: SmsParser.ref(unparsed.body),
                                                  balancePaise: SmsParser.balance(unparsed.body), rawHash: unparsed.rawHash, raw: unparsed.body)
                    r.amountPaise = p; r.direction = direction
                    r.counterparty = merchant.trimmed.isEmpty ? nil : merchant.trimmed
                    r.accountLast4 = AccountKeys.validLast4(last4) ? String(last4.suffix(4)) : nil
                    r.timestamp = Clock.ms(date)
                    model.addAIRead(r, unparsedId: unparsed.id, markAI: start != nil)
                    dismiss()
                }.disabled((StatementImporter.money(amount) ?? 0) == 0)
            }
        }
    }
}
