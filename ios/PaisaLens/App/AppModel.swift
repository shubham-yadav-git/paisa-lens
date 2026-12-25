import SwiftUI
import Combine
import LocalAuthentication
import UIKit

/// App-wide state: the repository, settings, the app lock and status messages.
@MainActor
final class AppModel: ObservableObject {
    static let shared = AppModel()

    let repo: Repository
    /// A file handed over by the share sheet / Files app.
    @Published var pendingOpenURL: URL?
    @Published var month = YearMonth.now()
    @Published var status: String?
    /// The "Undo" button shown with `status` (delete, hide, dismiss). Cleared with the toast.
    @Published var undo: UndoAction?
    @Published var locked = false
    @Published var dataUnavailable = false
    @Published var tab: Tab = .overview
    @Published var showShortcutGuide = false

    @Published var onboarded: Bool { didSet { if !isDemo { UserDefaults.standard.set(onboarded, forKey: "onboarded") } } }
    @Published var lockEnabled: Bool { didSet { if !isDemo { UserDefaults.standard.set(lockEnabled, forKey: "lockEnabled") } } }
    /// Settings toggle "Bill reminders" (default on).
    @Published private(set) var billReminders: Bool
    /// Shows the one-line explanation before iOS asks for notification permission.
    @Published var askReminderPermission = false
    /// DEBUG screenshots: a screen to open on the Overview tab (-PLScreen balances|cards|card|upcoming).
    @Published var demoScreen: String?
    /// Settings toggle "On-device AI" (default on; only matters when the model is available).
    @Published var aiEnabled: Bool {
        didSet {
            if !isDemo { UserDefaults.standard.set(aiEnabled, forKey: Self.AI_KEY) }
            if !aiEnabled { aiPairs.reset() }
        }
    }
    /// Apple's on-device model, or a fake in DEBUG screenshots (-PLAIFake, -PLAIOff).
    let aiReader: MessageReader
    let aiQueue = AIReadQueue()
    let aiPairs = AIPairQueue()
    private var pairSub: AnyCancellable?
    /// The last "Check for duplicates" result, shown where it was asked for.
    @Published var scanResult: String?
    static let AI_KEY = "aiEnabled"

    enum Tab: Hashable { case overview, transactions, insights, privacy }

    let isDemo: Bool
    /// Hosting unit tests: stay in memory, never open the on-disk database.
    let underTest = ProcessInfo.processInfo.environment["XCTestConfigurationFilePath"] != nil
    private var backgroundedAt: Date?
    private var versionSub: AnyCancellable?
    private var lastPlan: [PlannedReminder]?
    private var askedThisLaunch = false
    /// Re-lock after this long in the background.
    static let relockAfter: TimeInterval = 60

    private init() {
        let args = ProcessInfo.processInfo.arguments
        #if DEBUG
        isDemo = args.contains("-PLDemo")
        #else
        isDemo = false
        #endif
        onboarded = UserDefaults.standard.bool(forKey: "onboarded")
        lockEnabled = UserDefaults.standard.bool(forKey: "lockEnabled")
        billReminders = BillReminders.enabled
        aiEnabled = UserDefaults.standard.object(forKey: Self.AI_KEY) as? Bool ?? true
        #if DEBUG
        if args.contains("-PLDemo") && args.contains("-PLAIOff") { aiReader = FakeMessageReader(state: .notSupported) }
        else if args.contains("-PLDemo") && args.contains("-PLAIFake") { aiReader = DemoData.fakeAIReader }
        else { aiReader = AppleMessageReader() }
        #else
        aiReader = AppleMessageReader()
        #endif
        // Never touches disk until `start()`; tests and demo mode stay in memory.
        repo = try! Repository(store: nil)
        if underTest { return }
        // Imports and new messages: the AI looks at new questions in the background.
        pairSub = repo.$version.dropFirst().debounce(for: .seconds(2), scheduler: RunLoop.main).sink { [weak self] _ in
            MainActor.assumeIsolated { self?.judgePairs() }
        }
        #if DEBUG
        if isDemo {
            DemoData.seed(repo)
            if args.contains("-PLDemoHidden") { DemoData.seedHidden(repo) }
            if args.contains("-PLDemoAccounts") { DemoData.seedAccounts(repo) }
            if args.contains("-PLDemoBillPay") { DemoData.seedBillPayment(repo) }
            if args.contains("-PLDemoRecon") { DemoData.seedRecon(repo) }
            if args.contains("-PLAIFake") { DemoData.seedSkipped(repo) }
            if args.contains("-PLDemoDuplicates") { DemoData.seedDuplicates(repo) }
            onboarded = !args.contains("-PLOnboarding")
            if let i = args.firstIndex(of: "-PLTab"), i + 1 < args.count {
                tab = ["overview": .overview, "transactions": .transactions, "insights": .insights, "privacy": .privacy][args[i + 1]] ?? .overview
            }
            if args.contains("-PLGuide") { showShortcutGuide = true }
            if let i = args.firstIndex(of: "-PLScreen"), i + 1 < args.count { demoScreen = args[i + 1] }
            return
        }
        #endif
        locked = lockEnabled
        start()
        // Card events and recurring payments change with every write: keep reminders in step.
        versionSub = repo.$version.dropFirst().debounce(for: .seconds(1), scheduler: RunLoop.main).sink { [weak self] _ in
            MainActor.assumeIsolated { guard let self else { return }; Task { await self.rescheduleReminders() } }
        }
        let nc = NotificationCenter.default
        nc.addObserver(forName: UIApplication.protectedDataWillBecomeUnavailableNotification, object: nil, queue: .main) { [weak self] _ in
            MainActor.assumeIsolated { self?.repo.detachStore() }
        }
        nc.addObserver(forName: UIApplication.protectedDataDidBecomeAvailableNotification, object: nil, queue: .main) { [weak self] _ in
            MainActor.assumeIsolated { self?.start() }
        }
    }

    /// Opens the protected database (if the phone is unlocked) and drains messages the Shortcut
    /// captured while it was locked.
    func start() {
        guard !isDemo, !underTest else { return }
        guard UIApplication.shared.isProtectedDataAvailable else { dataUnavailable = true; return }
        if !repo.isOpen {
            do {
                let dir = try Storage.dataDirectory()
                let store = try SQLiteStore(url: dir.appendingPathComponent("paisalens.sqlite"))
                Storage.protectFiles(in: dir, .complete)
                try repo.attach(store)
                dataUnavailable = false
            } catch {
                dataUnavailable = true
                status = "Couldn't open the database: \(error.localizedDescription)"
                return
            }
        }
        drainSpool()
        Task { await rescheduleReminders() }
    }

    // MARK: duplicates

    func judgePairs() {
        guard aiEnabled else { return }
        aiPairs.run(repo, reader: aiReader)
    }

    /// "Check for duplicates": asks about new suspects and merges only balance-proven ones.
    func checkForDuplicates() {
        let r = repo.findDuplicates()
        var text = r.found == 0 ? "No new possible duplicates found" : "\(r.found) possible duplicate\(r.found == 1 ? "" : "s") found"
        if r.merged > 0 { text += " · \(r.merged) merged (same balance)" }
        scanResult = text
        toast(text, undo: r.undo.map { u in
            { [weak self] in
                guard let self else { return }
                let ok = self.repo.undoMerges(u)
                self.status = ok ? "Merge undone" : "Couldn't undo"
                if ok { self.scanResult = "Merge undone: kept as separate payments" }
            }
        })
        judgePairs()
    }

    /// "Same payment — combine" on one transaction, with Undo.
    func combine(keep: Int64, other: Int64) {
        guard let u = repo.combine(keep: keep, other: other) else { return }
        toast("Combined into one payment") { [weak self] in
            guard let self else { return }
            self.status = self.repo.undoMerges(u) ? "Merge undone" : "Couldn't undo"
        }
    }

    /// "Different payments": remembered.
    func keepSeparate(_ a: Int64, _ b: Int64) {
        repo.keepSeparate(a, b)
        status = "Kept as separate payments"
    }

    // MARK: money assistant

    /// Every card, hidden ones included (the "Hidden cards" list).
    var allCardSummaries: [CardSummary] {
        repo.cached("allCardSummaries") { Cards.summaries(events: repo.allCardEvents, txns: Array(repo.txns.values), now: Clock.nowMs(), book: repo.book) }
    }

    /// Cards the user hasn't hidden: the Credit cards section, net worth, Upcoming and reminders.
    var cardSummaries: [CardSummary] {
        repo.cached("cardSummaries") {
            let d = repo.dismissalSet()
            return allCardSummaries.filter { !d.hidesCard($0.last4) }
        }
    }

    /// Recurring payments over the whole history (Upcoming, Insights).
    var recurring: [Recurring] { repo.cached("recurring") { Insights().recurring(repo.views) } }

    func upcoming(cards: [CardSummary]) -> [UpcomingItem] {
        repo.cached("upcoming", cards.map(\.last4)) {
            let views = repo.views
            return Upcoming.items(recurring: recurring, txns: views, cards: cards, now: Clock.nowMs(), dismissed: repo.dismissalSet())
        }
    }

    /// `cards`: the visible cards (their dues come off net worth). Every known card, hidden or not,
    /// still counts as a card, so its limit "Bal" never shows up as a bank balance.
    func balances(cards: [CardSummary]) -> BalancesSummary {
        repo.cached("balances", cards.map(\.last4)) {
            Balances.compute(records: repo.records.values.sorted { $0.id < $1.id }.map(\.p),
                             cardLast4s: Set(repo.cardEvents.values.map(\.cardLast4)),
                             cardDuesPaise: Cards.duesPaise(cards), hiddenAccounts: repo.dismissalSet().hiddenAccounts, now: Clock.nowMs(),
                             book: repo.book)
        }
    }

    // MARK: my accounts

    /// Every account the app has seen or the user added, with transaction counts and last seen.
    var accounts: [Account] {
        repo.cached("accountsList") {
            let book = repo.book
            var count: [String: Int] = [:], last: [String: Int64] = [:]
            for t in repo.txns.values {
                guard let k = book.account(t.accountLast4)?.key else { continue }
                count[k, default: 0] += 1
                last[k] = max(last[k] ?? 0, t.timestamp)
            }
            for e in repo.cardEvents.values { let k = AccountKeys.key(e.cardLast4); last[k] = max(last[k] ?? 0, e.timestamp) }
            return book.accounts.values.map { a in
                var x = a; x.txnCount = count[a.key] ?? 0; x.lastSeen = last[a.key]; return x
            }.sorted { a, b in
                a.group != b.group ? AccountGroup.allCases.firstIndex(of: a.group)! < AccountGroup.allCases.firstIndex(of: b.group)!
                    : (a.txnCount != b.txnCount ? a.txnCount > b.txnCount : a.key < b.key)
            }
        }
    }

    func account(_ key: String) -> Account? { accounts.first { $0.key == key } }

    /// The stored row for an account, or a fresh one from what was detected.
    func row(for a: Account) -> AccountRow {
        repo.accountRows[a.key] ?? AccountRow(key: a.key, last4: a.last4, createdAt: Clock.nowMs())
    }

    /// "Updated 12 transactions" with Undo (puts the previous row back and recomputes).
    func saveAccount(_ row: AccountRow) {
        let before = repo.accountRows[row.key]
        let n = repo.saveAccount(row)
        let msg = n == 0 ? "Saved" : "Updated \(n) transaction\(n == 1 ? "" : "s")"
        toast(msg) { [weak self] in
            guard let self else { return }
            let m = self.repo.setAccountRow(row.key, before)
            self.status = m == 0 ? "Undone" : "Undone · \(m) transaction\(m == 1 ? "" : "s") updated"
        }
    }

    /// Manual account (bank, last4 3–6 digits, type, nickname). Returns an error text or nil.
    func addAccount(bank: String, last4: String, type: AccountType, nickname: String) -> String? {
        let l4 = last4.trimmed
        guard AccountKeys.validLast4(l4) else { return "Enter 3 to 6 digits." }
        let key = AccountKeys.key(l4)
        if repo.book.accounts[key] != nil { return "That account is already in the list." }
        saveAccount(AccountRow(key: key, last4: l4, bank: bank.trimmed.isEmpty ? nil : bank.trimmed, type: type,
                               nickname: nickname.trimmed.isEmpty ? nil : nickname, manual: true, createdAt: Clock.nowMs()))
        return nil
    }

    func deleteAccount(_ key: String) {
        guard let before = repo.accountRows[key], repo.deleteAccount(key) else { return }
        toast("Account deleted") { [weak self] in self?.repo.setAccountRow(key, before) }
    }

    func addSelfId(_ text: String) {
        guard let id = SelfId.make(text) else { return }
        if repo.selfIds[id.value] != nil { status = "Already added"; return }
        let n = repo.addSelfId(id)
        toast(n == 0 ? "Added \(id.value)" : "Added \(id.value) · updated \(n) transaction\(n == 1 ? "" : "s")") { [weak self] in
            self?.repo.removeSelfId(id.value)
        }
    }

    func removeSelfId(_ id: SelfId) {
        let n = repo.removeSelfId(id.value)
        toast(n == 0 ? "Removed \(id.value)" : "Removed \(id.value) · updated \(n) transaction\(n == 1 ? "" : "s")") { [weak self] in
            self?.repo.addSelfId(id)
        }
    }

    /// Names and UPI IDs seen on both sides of transfers between your accounts.
    var selfIdSuggestions: [SelfId] {
        repo.cached("selfIdSuggestions") {
            AccountRules.suggestSelfIds(txns: Array(repo.txns.values), records: { self.repo.records(of: $0).map(\.p) }, book: repo.book)
        }
    }

    /// Statement import: the user's accounts to pick from (not credit cards).
    var statementAccounts: [Account] { AccountRules.statementChoices(repo.book) }

    /// Account to preselect for a statement file, from the account number printed in it. Reads the
    /// file without importing it; a locked PDF needs its password first.
    func statementAccountGuess(_ url: URL, password: String? = nil) -> Account? {
        let scoped = url.startAccessingSecurityScopedResource()
        defer { if scoped { url.stopAccessingSecurityScopedResource() } }
        let text: String
        if url.pathExtension.lowercased() == "pdf" {
            guard case .text(let t) = PdfText.extract(url, password: password) else { return nil }
            text = t
        } else {
            guard let h = try? FileHandle(forReadingFrom: url) else { return nil }
            defer { try? h.close() }
            let data = (try? h.read(upToCount: 16_384)) ?? Data()
            text = String(decoding: data, as: UTF8.self)
        }
        return AccountRules.preselect(text, choices: statementAccounts)
    }

    // MARK: delete, dismiss, hide

    struct UndoAction: Identifiable {
        let id = UUID()
        /// The toast text it belongs to; another status message hides the button.
        let message: String
        let perform: @MainActor () -> Void
    }

    private func toast(_ message: String, undo action: (@MainActor () -> Void)?) {
        status = message
        undo = action.map { UndoAction(message: message, perform: $0) }
    }

    /// Deletes after the user confirmed; the toast offers Undo for 5 s.
    func deleteTxns(_ ids: [Int64]) {
        guard let d = repo.deleteTxns(ids) else { return }
        toast(d.count == 1 ? "Transaction deleted" : "\(d.count) transactions deleted") { [weak self] in
            guard let self else { return }
            self.status = self.repo.undoDelete(d) ? (d.count == 1 ? "Transaction restored" : "\(d.count) transactions restored") : "Couldn't undo"
        }
    }

    static let DELETE_CONFIRM = "It won't come back if the same SMS or statement is read again."

    private func dismiss(_ key: String, _ kind: DismissalKind, until: Int64? = nil, message: String) {
        let before = repo.dismiss(key, kind: kind, untilEpochDay: until)
        toast(message) { [weak self] in self?.repo.setDismissal(key, before) }
    }

    /// "Skip this time": only this occurrence, kept until a week after its day.
    func skipOnce(_ u: UpcomingItem) {
        dismiss(DismissalKeys.skip(u.dismissKey, day: u.dueDay), .SKIP, until: u.dueDay + DismissalKeys.SKIP_DAYS,
                message: "Skipped \(u.title) for \(Fmt.epochDay(u.dueDay))")
    }

    /// "Not a regular bill": gone from Upcoming and reminders for good.
    func notABill(_ u: UpcomingItem) {
        dismiss(u.dismissKey, .NOT_BILL, message: "\(u.title) won't show in Upcoming")
    }

    func hideAccount(_ last4: String) {
        dismiss(DismissalKeys.account(last4), .HIDE_ACCOUNT, message: "\(repo.book.account(last4)?.displayName ?? "Account ••\(last4)") hidden")
    }

    func hideCard(_ last4: String) {
        dismiss(DismissalKeys.card(last4), .HIDE_CARD, message: "\(repo.book.nickname(last4) ?? "Card ••\(last4)") hidden")
    }

    /// Active dismissals in a group, newest first.
    func hidden(_ group: HiddenGroup) -> [Dismissal] {
        let today = EpochDay.from(ms: Clock.nowMs(), zone: repo.zone)
        return repo.allDismissals.filter { group.kinds.contains($0.kind) && $0.isActive(today: today) }
    }

    func hiddenCount(_ group: HiddenGroup) -> Int { hidden(group).count }

    /// "HDFC Bank ••1234", "ICICI Bank ••4002", "Netflix", "Airtel · 30 Dec".
    func dismissalTitle(_ d: Dismissal) -> String {
        func cardName(_ l4: String) -> String { allCardSummaries.first { $0.last4 == l4 }?.title ?? "Card ••\(l4)" }
        func itemName(_ key: String) -> String {
            if key.hasPrefix("card:"), let l4 = DismissalKeys.last4(key) { return "\(cardName(l4)) bill" }
            return repo.allTxns.first { Similarity.key($0.displayName) == key || $0.counterparty.map(Similarity.key) == key }?.displayName
                ?? key.capitalized
        }
        switch d.kind {
        case .HIDE_ACCOUNT:
            let l4 = DismissalKeys.last4(d.key) ?? d.key
            if let a = repo.book.account(l4), a.nickname != nil || a.bank != "Account" { return a.fullName }
            let rec = repo.records.values.filter { $0.p.accountLast4 == l4 }.max { $0.p.timestamp < $1.p.timestamp }
            return rec.map { "\(Banks.displayName(sender: $0.p.sender, body: $0.p.raw)) ••\(l4)" } ?? "Account ••\(l4)"
        case .HIDE_CARD: return cardName(DismissalKeys.last4(d.key) ?? d.key)
        case .NOT_BILL: return itemName(d.key)
        case .SKIP:
            guard let p = DismissalKeys.parseSkip(d.key) else { return d.key }
            return "\(itemName(p.itemKey)) · \(Fmt.epochDay(p.day))"
        }
    }

    func dismissalDetail(_ d: Dismissal) -> String {
        switch d.kind {
        case .SKIP: return "Skipped this time"
        case .NOT_BILL: return "Not a regular bill · no reminders"
        case .HIDE_ACCOUNT: return "Hidden from balances and net worth"
        case .HIDE_CARD: return "Hidden from cards, net worth, Upcoming and reminders"
        }
    }

    func showAgain(_ d: Dismissal) {
        repo.restoreDismissal(d.key)
        toast("Shown again") { [weak self] in self?.repo.setDismissal(d.key, d) }
    }

    // MARK: bill reminders

    /// Recomputes the reminders and replaces the pending ones. Cheap no-op when nothing changed.
    func rescheduleReminders() async {
        guard !isDemo, !underTest, repo.isOpen else { return }
        guard billReminders else {
            if lastPlan != [] { await BillReminders.removeAll(); lastPlan = [] }
            return
        }
        let cards = cardSummaries
        let plan = ReminderPlan.plan(cards: cards, upcoming: upcoming(cards: cards), now: Clock.nowMs(), dismissed: repo.dismissalSet())
        if plan == lastPlan { return }
        switch await BillReminders.authorization() {
        case .authorized, .provisional, .ephemeral:
            await BillReminders.apply(plan)
            lastPlan = plan
        case .notDetermined:
            // Ask the first time a reminder would be scheduled, only with the app in front of the user.
            if !plan.isEmpty && !askedThisLaunch && onboarded && !locked && UIApplication.shared.applicationState == .active {
                askedThisLaunch = true
                askReminderPermission = true
            }
        default:
            break
        }
    }

    /// "Allow" in the explanation alert.
    func allowReminders() {
        askReminderPermission = false
        Task {
            if !(await BillReminders.requestPermission()) { setBillRemindersStored(false) }
            lastPlan = nil
            await rescheduleReminders()
        }
    }

    /// "Not now": turn the toggle off so nothing nags; it can be turned on again in Privacy.
    func declineReminders() {
        askReminderPermission = false
        setBillRemindersStored(false)
    }

    /// The Settings toggle.
    func setBillReminders(_ on: Bool) {
        setBillRemindersStored(on)
        lastPlan = nil
        Task {
            if on {
                switch await BillReminders.authorization() {
                case .notDetermined:
                    if !(await BillReminders.requestPermission()) { setBillRemindersStored(false); return }
                case .denied:
                    status = "Allow notifications for Paisa Lens in iOS Settings to get bill reminders."
                default: break
                }
            }
            await rescheduleReminders()
        }
    }

    private func setBillRemindersStored(_ on: Bool) {
        billReminders = on
        if !isDemo { BillReminders.enabled = on }
    }

    @discardableResult
    func drainSpool() -> Int {
        guard repo.isOpen, !underTest, let spool = try? Spool.default() else { return 0 }
        var added = 0
        spool.drain { item in
            if case .added(_, let o) = MessageIngest.logLive(item, into: repo), o != .DUPLICATE { added += 1 }
        }
        if added > 0 { status = "\(added) message\(added == 1 ? "" : "s") from Shortcuts added" }
        return added
    }

    // MARK: lock

    func scenePhaseChanged(_ phase: ScenePhase) {
        switch phase {
        case .background:
            // Timed from .background, not .inactive: the Face ID prompt itself makes the app inactive.
            backgroundedAt = Date()
        case .active:
            if lockEnabled, let t = backgroundedAt, Date().timeIntervalSince(t) >= Self.relockAfter { locked = true }
            backgroundedAt = nil
            start()
        default: break
        }
    }

    func unlock() {
        let ctx = LAContext()
        ctx.localizedFallbackTitle = "Use passcode"
        var err: NSError?
        guard ctx.canEvaluatePolicy(.deviceOwnerAuthentication, error: &err) else {
            // No passcode set on the device: nothing to authenticate against.
            locked = false; lockEnabled = false
            status = "Set a device passcode to use the app lock."
            return
        }
        ctx.evaluatePolicy(.deviceOwnerAuthentication, localizedReason: "Unlock Paisa Lens") { ok, _ in
            Task { @MainActor in if ok { self.locked = false } }
        }
    }

    /// Turning the lock on or off needs a successful authentication first.
    func setLock(_ on: Bool) {
        let ctx = LAContext()
        var err: NSError?
        guard ctx.canEvaluatePolicy(.deviceOwnerAuthentication, error: &err) else {
            status = "Set a passcode in iOS Settings first."
            return
        }
        ctx.evaluatePolicy(.deviceOwnerAuthentication, localizedReason: on ? "Turn on app lock" : "Turn off app lock") { ok, _ in
            Task { @MainActor in if ok { self.lockEnabled = on } }
        }
    }

    // MARK: imports

    func pasteMessages(_ text: String) -> String {
        let res = MessageIngest.parsePasted(text)
        let counts = repo.ingestAll(res.records)
        let cards = repo.addCardEvents(res.cards)
        for u in res.unparsed { repo.addUnparsed(sender: SmsParser.PASTE_SENDER, timestamp: Clock.nowMs(), body: u) }
        return Self.describe(counts, total: res.records.count, extra: [
            res.cards.isEmpty ? nil : "\(cards) credit-card alert\(cards == 1 ? "" : "s") added (\(res.cards.count - cards) already there)",
            res.unparsed.isEmpty ? nil : "\(res.unparsed.count) not understood (see Privacy → Skipped)",
            res.ignored == 0 ? nil : "\(res.ignored) ignored (OTP, promo or not a bank message)",
        ])
    }

    /// A PDF import that needs explaining: the lines left out, and for a statement that didn't read, a
    /// masked layout report the user can copy and send to the developer themselves. Kept in memory only.
    struct ImportIssue: Equatable { var lines: [String]; var layoutReport: String? }
    @Published var importIssue: ImportIssue?

    func importFile(_ url: URL, accountLast4: String?, password: String? = nil) -> ImportResult {
        importIssue = nil
        var notice: String? = nil
        let scoped = url.startAccessingSecurityScopedResource()
        defer {
            if scoped { url.stopAccessingSecurityScopedResource() }
            // Files opened via the share sheet are copied into Documents/Inbox; don't keep them.
            if url.path.contains("/Documents/Inbox/") { try? FileManager.default.removeItem(at: url) }
        }
        // Manual accounts may have up to 6 digits; rows store the last 4 like SMS do.
        let acct = accountLast4.flatMap { AccountKeys.validLast4($0) ? String($0.suffix(4)) : nil }
        let name = url.lastPathComponent
        let report: StatementImporter.Report
        if url.pathExtension.lowercased() == "pdf" {
            switch PdfText.extract(url, password: password) {
            case .locked: return .needsPassword
            case .failed:
                // No pages: PDFKit couldn't open the file at all. Else it opened but holds no text.
                let pages = PdfText.pageCount(url)
                importIssue = ImportIssue(lines: [], layoutReport: LayoutReport.failure(stage: pages == 0 ? "open" : "no text", pages: pages))
                return .message(ImportNotice.UNREADABLE_PDF)
            case .text(let t):
                report = PdfStatementParser.parse(fileName: name, text: t, accountLast4: acct)
                notice = ImportNotice.message(report)
                if notice != nil || ImportNotice.needsReport(report) {
                    importIssue = ImportIssue(
                        lines: report.skippedLines + report.statusLines,
                        layoutReport: ImportNotice.needsReport(report) ? LayoutReport.of(text: t, pages: PdfText.pageCount(url), report) : nil)
                }
                if report.records.isEmpty { return .message(notice ?? ImportNotice.NOTHING) }
            }
        } else if url.pathExtension.lowercased() == "plb" {
            return .backup(url)
        } else if url.pathExtension.lowercased() == "mbox" {
            return .message(importMbox(url))
        } else {
            guard let data = try? Data(contentsOf: url) else { return .message("Couldn't read that file.") }
            let text = String(data: data, encoding: .utf8) ?? String(decoding: data, as: UTF8.self)
            report = StatementImporter.import(fileName: name, content: text, accountLast4: acct)
            if !report.headerFound {
                // Maybe it's exported messages rather than a statement.
                let pasted = MessageIngest.parsePasted(text)
                if !pasted.records.isEmpty || !pasted.cards.isEmpty { return .message(pasteMessages(text)) }
                return .message("Couldn't find Date / Debit / Credit columns in this file.")
            }
        }
        // The row hash includes the account: rows imported before without one are the same rows.
        let fresh = report.records.filter { r in
            guard r.accountLast4 != nil else { return true }
            return !repo.knowsHash(rawHashOf(.STATEMENT, "", r.timestamp, r.raw.lowercased()))
        }
        var counts = repo.ingestAll(fresh)
        if fresh.count < report.records.count { counts[.DUPLICATE, default: 0] += report.records.count - fresh.count }
        var msg = Self.describe(counts, total: report.records.count, extra: [report.skippedRows > 0 ? "\(report.skippedRows) row\(report.skippedRows == 1 ? "" : "s") skipped" : nil])
        if let notice { msg += ". " + notice }
        // Kept even when every row was already there, so the report can be reopened.
        if let id = saveStatementImport(report, fileName: name, accountLast4: acct) { return .statement(msg, id) }
        return .message(msg)
    }

    /// The statement's figures (reconciliation spec "Statement meta"), for a statement of one account.
    func saveStatementImport(_ report: StatementImporter.Report, fileName: String, accountLast4: String?, now: Int64 = Clock.nowMs()) -> Int64? {
        guard let acct = accountLast4, !report.records.isEmpty else { return nil }
        let days = report.records.map { EpochDay.from(ms: $0.timestamp, zone: repo.zone) }
        let key = repo.book.account(acct)?.key ?? AccountKeys.key(acct)
        return repo.addStatementImport(StatementImport(
            id: 0, accountKey: key, fileName: fileName, fromDay: days.min(), toDay: days.max(),
            openingPaise: report.openingPaise, closingPaise: report.closingPaise, rows: report.records.count,
            skipped: report.skippedRows, skippedLines: report.skippedLines, importedAt: now))
    }

    // MARK: on-device AI

    var aiAvailability: AIAvailability { aiReader.availability() }

    /// The skipped-message AI actions show only when the OS reports the model available and the
    /// toggle is on.
    static func showsAIActions(enabled: Bool, reader: MessageReader) -> Bool { enabled && reader.isAvailable() }
    var showsAIActions: Bool { Self.showsAIActions(enabled: aiEnabled, reader: aiReader) }

    /// `markAI` false: values the user typed after a rejected / failed reading (no "AI" badge).
    func addAIRead(_ r: ParsedRecord, unparsedId: Int64, markAI: Bool = true) {
        let o = repo.addAIRead(r, unparsedId: unparsedId, markAI: markAI)
        aiQueue.forget(unparsedId)
        status = o == .DUPLICATE ? "Already there: matched an existing transaction" : (o == .MERGED ? "Matched an existing transaction" : "Added")
    }

    func notATransaction(_ unparsedId: Int64) {
        repo.dismissUnparsed(unparsedId)
        aiQueue.forget(unparsedId)
    }

    // MARK: reconciliation

    /// The report for an account and period, with the statement it was opened from (or one
    /// imported for that account whose rows fall inside the period).
    func reconRequest(accountKey: String, period: ReconPeriod) -> ReconRequest {
        let stmt = repo.statementImports(for: accountKey).first { s in s.period.map { $0.fromDay >= period.fromDay && $0.toDay <= period.toDay } ?? false }
        return ReconRequest(accountKey: accountKey, period: period, statementId: stmt?.id)
    }

    func reconRequest(statementId: Int64) -> ReconRequest? {
        guard let s = repo.statementImports[statementId], let k = s.accountKey, let p = s.period else { return nil }
        return ReconRequest(accountKey: k, period: p, statementId: s.id)
    }

    func reconReport(_ req: ReconRequest) -> Reconcile.Report {
        repo.cached("recon", req) {
            let book = repo.book
            let scope = ReconScope(key: req.accountKey, book: book)
            let txns = Array(repo.txns.values)
            let recs: (Int64) -> [ParsedRecord] = { self.repo.records(of: $0).map(\.p) }
            let cards = Set(repo.cardEvents.values.map(\.cardLast4)).union(book.accounts.values.filter { $0.type == .CREDIT_CARD }.map(\.last4))
            let obs = Reconcile.observations(txns: txns, records: recs, scope: scope, creditCards: cards)
            return Reconcile.report(scope: scope, period: req.period, txns: txns, records: recs, balances: obs,
                                    reviews: Array(repo.reviews.values), statement: req.statementId.flatMap { repo.statementImports[$0] },
                                    kept: repo.reconKept, zone: repo.zone)
        }
    }

    /// "✓ reconciled to 30 Nov" for an account (by any of its last4s).
    func reconciledLabel(_ last4OrKey: String) -> String? {
        let key = last4OrKey.hasPrefix("acct:") ? last4OrKey : (repo.book.account(last4OrKey)?.key ?? AccountKeys.key(last4OrKey))
        return repo.reconciled(key).map { "✓ reconciled to \(Fmt.epochDay($0.throughDay))" }
    }

    func reconMarkFailed(_ id: Int64) {
        guard let s = repo.markFailed(id) else { return }
        toast("Marked as failed · excluded") { [weak self] in self?.repo.restore(s) }
    }

    func reconMove(_ id: Int64, to a: Account) {
        guard let s = repo.moveTxn(id, toLast4: a.last4) else { return }
        toast("Moved to \(a.displayName)") { [weak self] in self?.repo.restore(s) }
    }

    func reconKeep(_ id: Int64) {
        repo.setKept(id, true)
        toast("Kept") { [weak self] in self?.repo.setKept(id, false) }
    }

    /// "Accept difference": an adjustment inside the gap (or the statement's period) closes the chain.
    func acceptDifference(_ r: Reconcile.Report) {
        let diff = r.balanceDifferencePaise
        guard diff != 0 else { return }
        let ts: Int64
        if r.statementCheck == nil, let g = r.chainCheck?.gap { ts = g.to.timestamp - 1 }
        else { ts = EpochDay.ms((r.statementCheck?.period ?? r.period).toDay, hour: StatementImporter.STATEMENT_HOUR, zone: repo.zone) }
        let id = repo.addAdjustment(accountLast4: AccountKeys.last4(r.scope.key), amountPaise: abs(diff), direction: diff > 0 ? .CREDIT : .DEBIT, timestamp: ts)
        toast("Adjustment of \(Amounts.format(abs(diff))) added") { [weak self] in self?.repo.deleteTxns([id]) }
    }

    func markReconciled(_ r: Reconcile.Report) {
        repo.markReconciled(accountKey: r.scope.key, throughDay: r.throughDay, closingPaise: r.closingPaise)
        let mark = repo.reconciled(r.scope.key)
        toast("Reconciled ✓ through \(Fmt.epochDay(r.throughDay))") { [weak self] in if let m = mark { self?.repo.unmarkReconciled(m) } }
    }

    /// "Add manually" for a skipped statement row: a statement row of its own, so the check closes.
    func addSkippedRow(_ line: String, statement s: StatementImport, amountPaise: Int64, direction: Direction, day: Int64) -> Repository.Outcome {
        repo.addStatementRow(line, statement: s, amountPaise: amountPaise, direction: direction, day: day)
    }

    /// Google Takeout mail export: streamed; only bank alerts and order confirmations are kept.
    func importMbox(_ url: URL) -> String {
        var found: [ParsedRecord] = []
        let read: Int
        do {
            read = try Mbox.read(fileURL: url) { e in
                if let r = EmailParser.parse(sender: e.from, subject: e.subject, body: e.body, timestamp: e.dateMs ?? Clock.nowMs()) { found.append(r) }
            }
        } catch { return "Couldn't read that file." }
        if read == 0 { return "No emails found in this file. Pick the .mbox from your Takeout download (tap the .zip in Files to unzip it first)." }
        let counts = repo.ingestAll(found)
        return "Read \(read) emails. " + Self.describe(counts, total: found.count)
    }

    /// `.statement`: imported for one account; the id opens its reconciliation report.
    enum ImportResult { case message(String), statement(String, Int64), needsPassword, backup(URL) }

    static func describe(_ c: [Repository.Outcome: Int], total: Int, extra: [String?] = []) -> String {
        if total == 0 && extra.allSatisfy({ $0 == nil }) { return "Nothing to add." }
        var parts = ["\(c[.ADDED] ?? 0) new", "\(c[.MERGED] ?? 0) matched existing", "\(c[.DUPLICATE] ?? 0) already there"]
        if let l = c[.LINKED], l > 0 { parts.append("\(l) linked") }
        if let a = c[.ASKED], a > 0 { parts.append("\(a) to review") }
        return "Read \(total): " + parts.joined(separator: ", ") + extra.compactMap { $0 }.map { ". " + $0 }.joined()
    }

    // MARK: data

    func wipeAll() {
        try? repo.wipe()
        undo = nil
        lastPlan = nil
        Task { await BillReminders.removeAll(delivered: true) }
        if !isDemo { UserDefaults.standard.removeObject(forKey: BillReminders.enabledKey) }
        billReminders = true
        aiQueue.reset()
        aiPairs.reset()
        scanResult = nil
        if !isDemo { UserDefaults.standard.removeObject(forKey: Self.AI_KEY) }
        aiEnabled = true
        (try? Spool.default())?.clear()
        Connections.reset()
        if let docs = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask).first {
            try? FileManager.default.removeItem(at: docs.appendingPathComponent("Inbox"))
        }
        lockEnabled = false
        onboarded = false
        status = "All data deleted from this iPhone."
    }
}
