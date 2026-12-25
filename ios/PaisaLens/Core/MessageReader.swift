import Foundation

// On-device AI for messages the parsers skipped (docs/specs/on-device-ai.md). The model only
// proposes; `AIValidation` checks every field against the original text before anything can be
// added, and nothing is added without the user's tap. Message text is never logged.

/// What a model read from one message (fields as written in the text).
struct AICandidate: Equatable, Sendable {
    var isTransaction: Bool
    /// As written, e.g. "1,250" or "Rs. 450.00".
    var amount: String?
    /// "DEBIT" / "CREDIT".
    var direction: String?
    var merchant: String?
    var date: String?
    var accountLast4: String?
    /// payment / refund / reversal / failed / bill payment / cash withdrawal.
    var kind: String?
    /// 0–1.
    var confidence: Double
}

/// What the OS says about the model.
enum AIAvailability: Equatable, Sendable {
    case available
    /// This phone can't run it (or the OS is older than iOS 26).
    case notSupported
    /// Apple Intelligence is turned off in Settings.
    case notEnabled
    /// Downloading or getting ready.
    case downloading
    /// Forced off (DEBUG screenshots) or another reason.
    case unavailable

    var isAvailable: Bool { self == .available }

    var label: String {
        switch self {
        case .available: "Available"
        case .notSupported: "Not supported on this iPhone"
        case .notEnabled: "Turn on Apple Intelligence in Settings to use it"
        case .downloading: "Model downloading"
        case .unavailable: "Not available"
        }
    }
}

/// One interface per platform; a fake for tests.
protocol MessageReader: Sendable {
    func availability() -> AIAvailability
    func read(text: String, sender: String, timestamp: Int64) async throws -> AICandidate?
    /// A second opinion on two records that may be one payment (nil: no answer).
    func compare(_ a: PairSide, _ b: PairSide) async throws -> AIPairOpinion?
    /// 1–2 sentences from the "Why this?" line texts, and nothing else (nil: no answer).
    func summarize(lines: [String]) async throws -> String?
}

extension MessageReader {
    func isAvailable() -> Bool { availability().isAvailable }
    func compare(_ a: PairSide, _ b: PairSide) async throws -> AIPairOpinion? { nil }
    func summarize(lines: [String]) async throws -> String? { nil }
}

/// Tests and DEBUG demo: answers from a table (by exact text), else nil.
struct FakeMessageReader: MessageReader {
    var state: AIAvailability = .available
    var answers: [String: AICandidate] = [:]
    var fallback: AICandidate? = nil
    /// Opinions by the two texts, in either order.
    var pairAnswers: [Set<String>: AIPairOpinion] = [:]
    var pairFallback: AIPairOpinion? = nil
    /// The "Why this?" summary, whatever the lines.
    var summary: String? = nil
    func summarize(lines: [String]) async throws -> String? { summary }
    func compare(_ a: PairSide, _ b: PairSide) async throws -> AIPairOpinion? { pairAnswers[[a.text, b.text]] ?? pairFallback }
    func availability() -> AIAvailability { state }
    func read(text: String, sender: String, timestamp: Int64) async throws -> AICandidate? { answers[text] ?? fallback }
}

/// Result of checking a candidate against the text.
enum AIValidation: Equatable {
    case accepted(ParsedRecord)
    case rejected(Reason)

    enum Reason: String, Equatable {
        case notATransaction, nonTransactionText, noAmount, amountNotInText, noDirection, directionConflict, lowConfidence
        var message: String {
            switch self {
            case .notATransaction: "Not a transaction"
            case .nonTransactionText: "Looks like an OTP, offer, reminder or balance alert"
            case .noAmount: "No amount found"
            case .amountNotInText: "The amount isn't in the message"
            case .noDirection: "Couldn't tell money in from money out"
            case .directionConflict: "Money in / out doesn't match the message"
            case .lowConfidence: "Not sure enough"
            }
        }
    }

    var record: ParsedRecord? { if case .accepted(let r) = self { return r }; return nil }

    static let MIN_CONFIDENCE_WITHOUT_WORD = 0.8
    private static let NUMBER = Rx(#"(?<!\d)(?<!\d\.)"# + Amounts.NUM)

    /// Accepts only if every rule of the spec holds. `rawHash` / `sender` / `timestamp`: the
    /// skipped message's, so the record goes through normal ingest as that message.
    static func validate(_ c: AICandidate, text: String, sender: String, timestamp: Int64, rawHash: String,
                         zone: TimeZone = .current, now: Int64 = Clock.nowMs()) -> AIValidation {
        guard c.isTransaction else { return .rejected(.notATransaction) }
        if SmsParser.isNonTransaction(text) { return .rejected(.nonTransactionText) }

        // Amount: parsed with the app's own parser, and one of the INR amounts in the text.
        // The model may add a currency ("Rs. 1,250"): the number is read with the app's amount parser.
        guard let raw = c.amount, let num = Self.NUMBER.find(raw)?.g(1), let p = Amounts.toPaise(num), p > 0 else { return .rejected(.noAmount) }
        guard SmsParser.inrAmounts(text).contains(p) else { return .rejected(.amountNotInText) }

        // Direction: an explicit word decides; without one only a confident model.
        guard let d = c.direction.flatMap({ Direction(rawValue: $0.trimmed.uppercased()) }) else { return .rejected(.noDirection) }
        if let word = SmsParser.explicitDirection(text) {
            if word != d { return .rejected(.directionConflict) }
        } else if c.confidence < MIN_CONFIDENCE_WITHOUT_WORD {
            return .rejected(.lowConfidence)
        }

        let acct = c.accountLast4.flatMap { inText(last4: $0, text) }
        let merchant = c.merchant.flatMap { inText(merchant: $0, text) }

        // Date: from the text with the app's helper; the message's own time when it's the same day
        // (or the text has none). A date the model gives that isn't in the text is ignored.
        var ts = timestamp
        var timeKnown = sender != SmsParser.PASTE_SENDER
        if let td = MessageText.date(in: text, zone: zone, now: now),
           EpochDay.from(ms: td.ts, zone: zone) != EpochDay.from(ms: timestamp, zone: zone) {
            ts = td.ts; timeKnown = td.timeKnown
        }

        let kind = Self.kind(c.kind, text: text)
        let lower = text.lowercased()
        let channel: Channel = lower.contains("upi") || lower.contains("@") ? .UPI : lower.contains("card") ? .CARD
            : kind == .CASH_WITHDRAWAL ? .ATM : (lower.contains("neft") || lower.contains("imps") || lower.contains("rtgs")) ? .NETBANKING : .OTHER
        return .accepted(ParsedRecord(source: .SMS, sender: sender, timestamp: ts, amountPaise: p, direction: d, kind: kind, channel: channel,
                                      ref: SmsParser.ref(text), accountLast4: acct, counterparty: merchant,
                                      balancePaise: SmsParser.balance(text), rawHash: rawHash, raw: text, timeKnown: timeKnown))
    }

    /// The last digits as a standalone or masked number in the text ("XX1234", "*1234", "a/c 1234"),
    /// never inside a longer number such as a reference.
    static func inText(last4 raw: String, _ text: String) -> String? {
        let l = raw.filter(\.isNumber)
        guard (3...6).contains(l.count) else { return nil }
        let rx = Rx(#"(?<![0-9])(?:[x*•.]*)"# + l + #"(?![0-9])"#, ignoreCase: true)
        return rx.contains(text) ? String(l.suffix(4)) : nil
    }

    /// The merchant as written in the text (case-insensitive, at least 3 characters).
    static func inText(merchant raw: String, _ text: String) -> String? {
        let m = raw.collapseSpaces().trimmed
        guard m.count >= 3, text.range(of: m, options: [.caseInsensitive, .diacriticInsensitive]) != nil else { return nil }
        return String(m.prefix(40))
    }

    static func kind(_ s: String?, text: String) -> Kind {
        switch s?.lowercased().replacingOccurrences(of: "_", with: " ").trimmed {
        case "refund": return .REFUND
        case "reversal": return .REVERSAL
        case "failed": return .FAILED
        case "bill payment": return .BILL_PAYMENT
        case "cash withdrawal": return .CASH_WITHDRAWAL
        default: return .PAYMENT
        }
    }

    /// "₹450 to Swiggy · debit · HDFC ••1234 · 1 Dec".
    static func preview(_ r: ParsedRecord, book: AccountBook) -> String {
        var parts = [Amounts.format(r.amountPaise) + (r.counterparty.map { r.direction == .DEBIT ? " to \($0)" : " from \($0)" } ?? "")]
        parts.append(r.direction == .DEBIT ? "debit" : "credit")
        if r.kind != .PAYMENT { parts.append(r.kind.label.lowercased()) }
        if let a = r.accountLast4 { parts.append(book.displayName(a) ?? "••\(a)") }
        parts.append(Fmt.short(r.timestamp))
        return parts.joined(separator: " · ")
    }
}
