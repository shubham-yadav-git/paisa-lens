import SwiftUI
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
    @Published var locked = false
    @Published var dataUnavailable = false
    @Published var tab: Tab = .overview
    @Published var showShortcutGuide = false

    @Published var onboarded: Bool { didSet { if !isDemo { UserDefaults.standard.set(onboarded, forKey: "onboarded") } } }
    @Published var lockEnabled: Bool { didSet { if !isDemo { UserDefaults.standard.set(lockEnabled, forKey: "lockEnabled") } } }

    enum Tab: Hashable { case overview, transactions, insights, privacy }

    let isDemo: Bool
    /// Hosting unit tests: stay in memory, never open the on-disk database.
    let underTest = ProcessInfo.processInfo.environment["XCTestConfigurationFilePath"] != nil
    private var backgroundedAt: Date?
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
        // Never touches disk until `start()`; tests and demo mode stay in memory.
        repo = try! Repository(store: nil)
        if underTest { return }
        #if DEBUG
        if isDemo {
            DemoData.seed(repo)
            onboarded = !args.contains("-PLOnboarding")
            if let i = args.firstIndex(of: "-PLTab"), i + 1 < args.count {
                tab = ["overview": .overview, "transactions": .transactions, "insights": .insights, "privacy": .privacy][args[i + 1]] ?? .overview
            }
            if args.contains("-PLGuide") { showShortcutGuide = true }
            return
        }
        #endif
        locked = lockEnabled
        start()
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
        for u in res.unparsed { repo.addUnparsed(sender: SmsParser.PASTE_SENDER, timestamp: Clock.nowMs(), body: u) }
        return Self.describe(counts, total: res.records.count, extra: [
            res.unparsed.isEmpty ? nil : "\(res.unparsed.count) not understood (see Privacy → Skipped)",
            res.ignored == 0 ? nil : "\(res.ignored) ignored (OTP, promo or not a bank message)",
        ])
    }

    func importFile(_ url: URL, accountLast4: String?, password: String? = nil) -> ImportResult {
        let scoped = url.startAccessingSecurityScopedResource()
        defer {
            if scoped { url.stopAccessingSecurityScopedResource() }
            // Files opened via the share sheet are copied into Documents/Inbox; don't keep them.
            if url.path.contains("/Documents/Inbox/") { try? FileManager.default.removeItem(at: url) }
        }
        let acct = accountLast4.flatMap { (3...4).contains($0.count) ? $0 : nil }
        let name = url.lastPathComponent
        let report: StatementImporter.Report
        if url.pathExtension.lowercased() == "pdf" {
            switch PdfText.extract(url, password: password) {
            case .locked: return .needsPassword
            case .failed: return .message("Couldn't read that PDF.")
            case .text(let t):
                report = PdfStatementParser.parse(fileName: name, text: t, accountLast4: acct)
                if report.records.isEmpty {
                    return .message("No transactions found in this PDF. If your bank offers a CSV or Excel download, import that instead.")
                }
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
                if !pasted.records.isEmpty { return .message(pasteMessages(text)) }
                return .message("Couldn't find Date / Debit / Credit columns in this file.")
            }
        }
        let counts = repo.ingestAll(report.records)
        return .message(Self.describe(counts, total: report.records.count, extra: [report.skippedRows > 0 ? "\(report.skippedRows) rows skipped" : nil]))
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

    enum ImportResult { case message(String), needsPassword, backup(URL) }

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
