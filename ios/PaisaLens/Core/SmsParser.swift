import Foundation

/// Turns bank / UPI / card alert SMS into `ParsedRecord`s. Port of Android's SmsParser.kt.
///
/// Privacy rule: only messages from alphanumeric business sender IDs (e.g. "AD-HDFCBK") are looked
/// at. Messages from personal phone numbers are ignored outright.
enum SmsParser {

    enum Result: Equatable {
        case parsed(ParsedRecord)
        /// Looked financial but no template matched.
        case unparsed(String)
        /// Not a transaction: OTP, promo, personal SMS, reminders. Never stored.
        case ignored

        var record: ParsedRecord? { if case .parsed(let r) = self { return r }; return nil }
    }

    /// Sender used when the Shortcut gives us no sender. It passes the business-sender check, so
    /// `parseUnattributed` additionally requires bank evidence in the text.
    static let UNKNOWN_SENDER = "IOSMSG"
    /// Sender for messages pasted into the app.
    static let PASTE_SENDER = "PASTED"

    private static let BUSINESS_SENDER = Rx(#"^(?:[A-Z]{2}-)?[A-Z0-9]{5,9}(?:-[A-Z])?$"#, ignoreCase: true)

    private static let IGNORE_PATTERNS = [
        Rx(#"\botp\b|one[ -]time password|verification code|\bcode is\b"#, ignoreCase: true),
        Rx(#"has requested (?:money|rs|inr|₹)|collect request|requesting (?:rs|inr|₹)"#, ignoreCase: true),
        Rx(#"will be debited|is due|due on|due date|will be (?:auto[- ]?)?debited|scheduled|mandate|e-?mandate|reminder|overdue"#, ignoreCase: true),
        Rx(#"pre-?approved|loan (?:of|up ?to)|apply now|win (?:rs|inr|₹|up)|offer|limit (?:increased|enhanced)|bit\.ly|congratulations"#, ignoreCase: true),
    ]

    private static let DEBIT_WORDS = Rx(#"\b(debited|debit|spent|sent|paid|withdrawn|purchase|deducted|transferred|dr)\b"#, ignoreCase: true)
    private static let CREDIT_WORDS = Rx(#"\b(credited|credit alert|received|deposited|refund(?:ed)?|reversed|reversal|cr)\b"#, ignoreCase: true)

    private static let NUM = Amounts.NUM
    private static let VERB_AMOUNT = Rx(#"(?:debited|credited|spent|withdrawn|sent|paid)\s+(?:by|for|with|of)?\s*"# + NUM, ignoreCase: true)
    private static let BALANCE = Rx(#"(?:avl|avbl|available|aval|clr|clear|total)?\.?\s*bal(?:ance)?\.?\s*(?:is|:|-)?\s*(?:rs\.?|inr|₹)?\s*:?\s*"# + NUM, ignoreCase: true)

    private static let REF_PATTERNS = [
        Rx(#"upi\s*ref(?:erence)?\.?\s*(?:no\.?|number)?\s*[:\-]?\s*(\d{9,})"#, ignoreCase: true),
        Rx(#"\bUPI[/:]\s*P2[AM]/(\d{9,})"#, ignoreCase: true),
        Rx(#"\bUPI[/:]\s*(\d{12})\b"#, ignoreCase: true),
        Rx(#"\(UPI\s*(?:ref)?\s*[:\-]?\s*(\d{9,})\)"#, ignoreCase: true),
        Rx(#"\b(?:rrn|utr)\s*(?:no\.?)?\s*[:\-]?\s*([A-Z0-9]{9,})"#, ignoreCase: true),
        Rx(#"\bref(?:\.|erence)?\s*(?:no\.?|num(?:ber)?|id)?\s*[:\-]?\s*(\d{6,})"#, ignoreCase: true),
        Rx(#"\btxn\s*(?:id|no\.?)\s*[:\-]?\s*([A-Z0-9]{8,})"#, ignoreCase: true),
    ]

    private static let ACCOUNT_PATTERNS = [
        Rx(#"\bcard\s*(?:no\.?)?\s*(?:ending|ending with|ending in)?\s*[:\-]?\s*[x*]*\s*(\d{4})\b"#, ignoreCase: true),
        Rx(#"\b(?:a/c|acct|account|ac)\.?\s*(?:no\.?)?\s*[:\-]?\s*[x*.]*\s*(\d{3,6})\b"#, ignoreCase: true),
    ]

    private static let COUNTERPARTY_PATTERNS = [
        Rx(#"\bUPI[/:]\s*P2[AM]/\d+/([A-Za-z0-9 &.@_\-]+?)(?:\s+(?:not you|on|ref)|[/.,]|$)"#, ignoreCase: true),
        Rx(#"\b(?:to|from|by)\s+VPA\s+([\w.\-]+@[A-Za-z]+)"#, ignoreCase: true),
        Rx(#"\btrf to\s+([A-Za-z0-9 &.\-]+?)(?:\s+(?:ref\w*|on|upi)\b|[.,]|$)"#, ignoreCase: true),
        Rx(#";\s*([A-Za-z0-9 &.\-]+?)\s+credited"#, ignoreCase: true),
        Rx(#"\bTo\s+([A-Za-z0-9 &.\-]+?)\s+On\b"#, ignoreCase: true),
        Rx(#"\bat\s+([A-Za-z0-9 &.*_\-]+?)(?:\s+(?:on|via|ref|txn|for)\b|[.,]|$)"#, ignoreCase: true),
        Rx(#"\b(?:from|by)\s+([A-Za-z0-9 &.\-]+?)(?:\s+(?:on|ref|via|upi)\b|[.(,]|$)"#, ignoreCase: true),
        Rx(#"\b([\w.\-]+@[A-Za-z]+)\b(?!\.)"#, ignoreCase: true),
    ]

    private static let FAILED = Rx(#"failed|declined|unsuccessful|could not be processed"#)
    private static let BAL_WORD = Rx(#"\bbal(?:ance)?\b"#)
    private static let BILL_RECEIVED = Rx(#"payment (?:of .{0,25})?(?:has been )?received.{0,40}credit card|credit card.{0,60}payment.{0,20}received|thank you for (?:the )?payment"#)
    private static let ATM = Rx(#"\batm\b|cash withdraw|withdrawn"#)
    private static let WALLET = Rx(#"added to (?:your )?(?:\w+ )?wallet|wallet (?:top ?up|load)|add money"#)
    private static let VPA = Rx(#"[\w.\-]+@[a-z]+\b"#)
    private static let NETBANK = Rx(#"\b(neft|imps|rtgs|net ?banking)\b"#)
    private static let BILL_NAME = Rx(#"\bcred\b|cc ?bill|credit ?card|cardbill"#, ignoreCase: true)

    static func isBusinessSender(_ sender: String) -> Bool {
        let s = sender.trimmed
        if s.hasPrefix("+") || s.allSatisfy({ $0.isNumber }) { return false }
        return BUSINESS_SENDER.matches(s)
    }

    static func parse(sender: String, body: String, timestamp: Int64) -> Result {
        if !isBusinessSender(sender) { return .ignored }
        let text = body.collapseSpaces()
        if IGNORE_PATTERNS.contains(where: { $0.contains(text) }) { return .ignored }

        let balanceMatch = BALANCE.find(text)
        guard let amount = firstAmountOutside(text, exclude: balanceMatch?.range) else {
            return (DEBIT_WORDS.contains(text) || CREDIT_WORDS.contains(text)) ? .unparsed("no amount") : .ignored
        }
        if amount <= 0 { return .ignored }

        let debitAt = DEBIT_WORDS.find(text)?.start ?? Int.max
        let creditAt = CREDIT_WORDS.find(text)?.start ?? Int.max
        let lower = text.lowercased()
        let failedWords = FAILED.contains(lower)
        if debitAt == Int.max && creditAt == Int.max && !failedWords {
            // Balance-only messages have no movement.
            return BAL_WORD.contains(lower) ? .ignored : .unparsed("no direction")
        }
        // A failed attempt with no verb was an outgoing payment.
        var direction: Direction = debitAt <= creditAt ? .DEBIT : .CREDIT

        let kind: Kind
        if failedWords && !lower.contains("revers") && !lower.contains("refund") { kind = .FAILED }
        else if lower.contains("revers") { kind = .REVERSAL }
        else if lower.contains("refund") { kind = .REFUND }
        else if lower.contains("cashback") && direction == .CREDIT { kind = .CASHBACK }
        else if BILL_RECEIVED.contains(lower) { kind = .BILL_PAYMENT }
        else if ATM.contains(lower) { kind = .CASH_WITHDRAWAL }
        else if WALLET.contains(lower) { kind = .WALLET_TOPUP }
        else { kind = .PAYMENT }
        if kind == .REVERSAL || kind == .REFUND || (kind == .BILL_PAYMENT && !lower.contains("debited")) {
            direction = .CREDIT
        }

        let channel: Channel
        if lower.contains("upi") || VPA.contains(lower) { channel = .UPI }
        else if lower.contains("card") { channel = .CARD }
        else if kind == .CASH_WITHDRAWAL { channel = .ATM }
        else if NETBANK.contains(lower) { channel = .NETBANKING }
        else if lower.contains("wallet") { channel = .WALLET }
        else { channel = .OTHER }

        let counterparty = findCounterparty(text)
        let billByName = counterparty.map { BILL_NAME.contains($0) } ?? false
        let finalKind: Kind = (kind == .PAYMENT && direction == .DEBIT && billByName) ? .BILL_PAYMENT : kind
        let s = sender.trimmed.uppercased()

        return .parsed(ParsedRecord(
            source: .SMS, sender: s, timestamp: timestamp, amountPaise: amount, direction: direction,
            kind: finalKind, channel: channel,
            ref: REF_PATTERNS.lazy.compactMap { $0.find(text)?.g(1) }.first?.uppercased(),
            accountLast4: ACCOUNT_PATTERNS.lazy.compactMap { $0.find(text)?.g(1) }.first.map { String($0.suffix(4)) },
            counterparty: counterparty,
            balancePaise: balanceMatch.flatMap { Amounts.toPaise($0.g(1)) },
            rawHash: rawHashOf(.SMS, s, timestamp, body),
            raw: body
        ))
    }

    /// Account, card, UPI or reference evidence: what separates a bank alert from a chat message.
    private static let BANK_EVIDENCE = Rx(#"\b(?:a/c|acct|account|card|upi|vpa|ref(?:no)?|rrn|utr|txn|neft|imps|rtgs|atm|avl|bal)\b|@[a-z]{2,}"#, ignoreCase: true)

    /// For text that reached us without a sender (Shortcuts with no Sender, pasted messages).
    /// A known phone-number sender is still refused, and the text must look like a bank alert.
    static func parseUnattributed(sender: String?, body: String, timestamp: Int64, fallbackSender: String = UNKNOWN_SENDER) -> Result {
        let s = sender?.trimmed ?? ""
        if !s.isEmpty {
            if isBusinessSender(s) { return parse(sender: s, body: body, timestamp: timestamp) }
            // Phone numbers and contact names are personal; never parsed.
            return .ignored
        }
        if !BANK_EVIDENCE.contains(body) { return .ignored }
        return parse(sender: fallbackSender, body: body, timestamp: timestamp)
    }

    private static func firstAmountOutside(_ text: String, exclude: NSRange?) -> Int64? {
        func ok(_ r: NSRange) -> Bool {
            guard let e = exclude else { return true }
            return !(r.location >= e.location && r.location < e.location + e.length)
        }
        if let m = Amounts.CURRENCY_AMOUNT.findAll(text).first(where: { ok($0.range) }) { return Amounts.toPaise(m.g(1)) }
        if let m = VERB_AMOUNT.findAll(text).first(where: { ok($0.range) }) { return Amounts.toPaise(m.g(1)) }
        if let m = Amounts.AMOUNT_THEN_CURRENCY.findAll(text).first(where: { ok($0.range) }) { return Amounts.toPaise(m.g(1)) }
        return nil
    }

    private static let NOT_A_NAME = Rx(#"^(?:your|you|a/?c|acct|account|card|bank|upi|the|ur|rs\.?|inr|vpa|atm|imps|neft|rtgs|nach|ecs|net ?banking|mobile ?banking|\d+.*)$"#, ignoreCase: true)
    private static let ACCOUNTISH = Rx(#"\b(?:a/c|acct|account|card)\b"#, ignoreCase: true)

    static func findCounterparty(_ text: String) -> String? {
        for p in COUNTERPARTY_PATTERNS {
            for m in p.findAll(text) {
                let v = m.g(1).trimmed.trimChars(".,- ")
                if v.utf16Count < 2 || v.utf16Count > 40 { continue }
                if NOT_A_NAME.matches(v) { continue }
                if ACCOUNTISH.contains(v) { continue }
                return v
            }
        }
        return nil
    }
}
