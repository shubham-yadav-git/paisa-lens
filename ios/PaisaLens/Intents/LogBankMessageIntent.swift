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
    static var isDiscoverable = true

    @Parameter(title: "Message", description: "The SMS text (Shortcut Input).", inputOptions: String.IntentInputOptions(multiline: true))
    var message: String

    @Parameter(title: "Sender", description: "Optional: the message sender, e.g. AD-HDFCBK. Phone numbers are ignored.")
    var sender: String?

    static var parameterSummary: some ParameterSummary {
        Summary("Log \(\.$message) in Paisa Lens") { \.$sender }
    }

    @MainActor
    func perform() async throws -> some IntentResult & ProvidesDialog {
        let now = Clock.nowMs()
        let item = Spool.Item(sender: sender?.trimmed.isEmpty == false ? sender : nil, text: message, timestamp: now)
        // Parse in memory first: ignored messages (OTP, promo, personal) never touch the disk.
        let result = SmsParser.parseUnattributed(sender: item.sender, body: item.text, timestamp: now)
        if case .ignored = result {
            return .result(dialog: "Not a bank transaction. Nothing saved.")
        }
        // Spool first: works even when the phone is locked and the database can't be opened.
        try Spool.default().add(item)
        let model = AppModel.shared
        if UIApplication.shared.isProtectedDataAvailable { model.start() }
        switch result {
        case .parsed(let r):
            let verb = r.direction == .DEBIT ? "Spent" : "Received"
            let who = r.counterparty.map { " · \(Categorizer.displayName($0))" } ?? ""
            return .result(dialog: "\(verb) \(Amounts.format(r.amountPaise))\(who). Logged in Paisa Lens.")
        default:
            return .result(dialog: "Saved for review in Paisa Lens (format not recognised).")
        }
    }
}

struct PaisaLensShortcuts: AppShortcutsProvider {
    static var appShortcuts: [AppShortcut] {
        AppShortcut(intent: LogBankMessageIntent(),
                    phrases: ["Log bank message in \(.applicationName)", "Add SMS to \(.applicationName)"],
                    shortTitle: "Log bank message",
                    systemImageName: "indianrupeesign.circle")
    }
}
