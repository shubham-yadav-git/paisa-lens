import AppIntents
import UIKit

/// "Log bank message": the bridge from iOS Shortcuts to Paisa Lens.
///
/// iOS doesn't let apps read SMS. Instead the user creates a Shortcuts personal automation
/// ("When I get a message containing debited → Log bank message with Shortcut Input"). The
/// automation runs on the iPhone and hands the message text to this intent, in the app's own process.
/// Nothing goes over the network.
struct LogBankMessageIntent: AppIntent {
    static var title: LocalizedStringResource = "Log bank message"
    static var description = IntentDescription(
        "Reads a bank or UPI SMS on this iPhone and adds the transaction to Paisa Lens. OTPs, promotions and personal messages are dropped without being saved.",
        categoryName: "Transactions")
    static var openAppWhenRun = false
    /// iOS 26+ replaced openAppWhenRun with supportedModes; without this the app is brought to the front.
    @available(iOS 26.0, *)
    static var supportedModes: IntentModes { .background }
    static var isDiscoverable = true

    @Parameter(title: "Message", description: "The SMS text (Shortcut Input).",
               inputOptions: String.IntentInputOptions(multiline: true),
               inputConnectionBehavior: .connectToPreviousIntentResult)
    var message: String

    @Parameter(title: "Sender", description: "Optional: the message sender, e.g. AD-HDFCBK. Phone numbers are ignored.")
    var sender: String?

    static var parameterSummary: some ParameterSummary {
        Summary("Log \(\.$message) in Paisa Lens") { \.$sender }
    }

    static func describe(_ e: CardEvent) -> String {
        switch e.type {
        case .STATEMENT:
            let due = e.dueDate.map { " due \(ReminderPlan.dayLabel($0))" } ?? ""
            return "\(e.issuer) card ••\(e.cardLast4): \(Amounts.format(e.amountPaise))\(due)."
        case .LIMIT: return "\(e.issuer) card ••\(e.cardLast4): available limit \(Amounts.format(e.amountPaise))."
        case .CREDIT_LIMIT: return "\(e.issuer) card ••\(e.cardLast4): credit limit \(Amounts.format(e.amountPaise))."
        }
    }

    @MainActor
    func perform() async throws -> some IntentResult & ProvidesDialog {
        let now = Clock.nowMs()
        Connections.noteSms(message, at: now)
        let item = Spool.Item(sender: sender?.trimmed.isEmpty == false ? sender : nil, text: message, timestamp: now)
        // Parse in memory first: ignored messages (OTP, promo, personal) never touch the disk.
        let result = SmsParser.parseUnattributed(sender: item.sender, body: item.text, timestamp: now)
        // SmsParser ignores card statements ("total amount due"), so check CardAlerts before dropping.
        let card = MessageIngest.cardEvent(sender: item.sender, body: item.text, timestamp: now)
        if case .ignored = result, card == nil {
            return .result(dialog: "Not a bank transaction. Nothing saved.")
        }
        // Spool first: works even when the phone is locked and the database can't be opened.
        try Spool.default().add(item)
        let model = AppModel.shared
        if UIApplication.shared.isProtectedDataAvailable {
            model.start()
            await model.rescheduleReminders()
        }
        switch result {
        case .parsed(let r):
            let verb = r.direction == .DEBIT ? "Spent" : "Received"
            let who = r.counterparty.map { " · \(Categorizer.displayName($0))" } ?? ""
            return .result(dialog: "\(verb) \(Amounts.format(r.amountPaise))\(who). Logged in Paisa Lens.")
        default:
            if let card { return .result(dialog: "\(Self.describe(card)) Logged in Paisa Lens.") }
            return .result(dialog: "Saved for review in Paisa Lens (format not recognised).")
        }
    }
}

/// "Log email": the same bridge for a Shortcuts Email automation. The automation can fire for
/// every email of an account; the text is checked in memory and anything that isn't a bank alert
/// or an order confirmation is dropped without being saved.
struct LogEmailIntent: AppIntent {
    static var title: LocalizedStringResource = "Log email"
    static var description = IntentDescription(
        "Reads a bank alert or order confirmation email on this iPhone and adds it to Paisa Lens. Every other email is dropped without being saved.",
        categoryName: "Transactions")
    static var openAppWhenRun = false
    /// iOS 26+ replaced openAppWhenRun with supportedModes; without this the app is brought to the front.
    @available(iOS 26.0, *)
    static var supportedModes: IntentModes { .background }
    static var isDiscoverable = true

    @Parameter(title: "Email", description: "The email (Shortcut Input).",
               inputOptions: String.IntentInputOptions(multiline: true),
               inputConnectionBehavior: .connectToPreviousIntentResult)
    var email: String

    @Parameter(title: "Subject", description: "Optional: the email subject.")
    var subject: String?

    @Parameter(title: "Sender", description: "Optional: the sender's address.")
    var sender: String?

    static var parameterSummary: some ParameterSummary {
        Summary("Log \(\.$email) in Paisa Lens") { \.$subject; \.$sender }
    }

    @MainActor
    func perform() async throws -> some IntentResult & ProvidesDialog {
        let now = Clock.nowMs()
        Connections.note(.email, at: now)
        let subj = subject?.trimmed.isEmpty == false ? subject : nil
        let from = sender?.trimmed.isEmpty == false ? sender : nil
        guard let r = EmailParser.parse(sender: from, subject: subj, body: email, timestamp: now) else {
            return .result(dialog: "Not a transaction email. Nothing saved.")
        }
        try Spool.default().add(Spool.Item(sender: from, text: email, timestamp: now, subject: subj, isEmail: true))
        if UIApplication.shared.isProtectedDataAvailable { AppModel.shared.start() }
        let what = r.source == .ORDER ? "Order" : (r.direction == .DEBIT ? "Spent" : "Received")
        let who = r.counterparty.map { " · \(Categorizer.displayName($0))" } ?? ""
        return .result(dialog: "\(what) \(Amounts.format(r.amountPaise))\(who). Logged in Paisa Lens.")
    }
}

/// When each Shortcuts automation last ran, so the setup screen can show it's connected.
/// Only a timestamp per automation is kept, never the message.
enum Connections {
    enum Kind: String, CaseIterable { case debited, credited, spent, sent, due, received, email }

    static func lastRun(_ k: Kind) -> Date? {
        let t = UserDefaults.standard.double(forKey: "conn.\(k.rawValue)")
        return t > 0 ? Date(timeIntervalSince1970: t) : nil
    }

    static func note(_ k: Kind, at ms: Int64) {
        UserDefaults.standard.set(Double(ms) / 1000, forKey: "conn.\(k.rawValue)")
    }

    /// The Message automations are keyed on these words, so the text says which one ran.
    static func noteSms(_ text: String, at ms: Int64) {
        let t = text.lowercased()
        for k in [Kind.debited, .credited, .spent, .sent, .due, .received] where t.contains(k.rawValue) { note(k, at: ms) }
    }

    static func reset() { Kind.allCases.forEach { UserDefaults.standard.removeObject(forKey: "conn.\($0.rawValue)") } }
}

struct PaisaLensShortcuts: AppShortcutsProvider {
    static var appShortcuts: [AppShortcut] {
        AppShortcut(intent: LogBankMessageIntent(),
                    phrases: ["Log bank message in \(.applicationName)", "Add SMS to \(.applicationName)"],
                    shortTitle: "Log bank message",
                    systemImageName: "indianrupeesign.circle")
        AppShortcut(intent: LogEmailIntent(),
                    phrases: ["Log email in \(.applicationName)"],
                    shortTitle: "Log email",
                    systemImageName: "envelope.badge")
    }
}
