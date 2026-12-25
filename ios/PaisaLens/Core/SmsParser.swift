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
        Rx(#"pre-?approved|loan (?:of|up ?to)|apply now|win (?:rs|inr|₹|up)|offer|limit (?:has been )?(?:increased|enhanced)|bit\.ly|congratulations"#, ignoreCase: true),
        // Counters, statements, EMI conversions, SIP registration and mandate set-up: no money moved.
        Rx(#"\bur \d+(?:st|nd|rd|th) upi txn|statement .{0,40}(?:sent|generated)|total (?:amount )?due|minimum (?:amount )?due|converted (?:in)?to emi|sip (?:request )?(?:is |has been )?registered|autopay .{0,40}(?:created|set ?up|registered)|mandate .{0,20}(?:created|registered)"#, ignoreCase: true),
    ]

    /// "USD 11.80 spent": the only INR figure in these is the card limit, so there's no INR amount to record.
    private static let FOREIGN_AMOUNT = Rx(#"\b(?:USD|EUR|GBP|AED|SGD|AUD|CAD|JPY|CHF|THB|MYR|HKD|SAR|QAR|NZD|CNY|LKR|NPR)\s?\d"#)
    /// Card limits are not balances and never the transaction amount.
    private static let LIMIT = Rx(#"(?:avl|avbl|available|aval)\.?\s*(?:credit\s*)?(?:lmt|limit)\s*(?:is)?\s*[:\-]?\s*(?:rs\.?|inr|₹)?\s*[:.]?\s*"# + Amounts.NUM, ignoreCase: true)

    private static let DEBIT_WORDS = Rx(#"\b(debited|debit|spent|sent|paid|withdrawn|purchase|deducted|transferred|dr|used (?:for|at)|inb txn|sip txn successful)\b"#, ignoreCase: true)
    private static let CREDIT_WORDS = Rx(#"\b(credited|credit alert|received|deposited|refund(?:ed)?|reversed|reversal|cr|loaded with|has credit for)\b"#, ignoreCase: true)
    /// "RAHUL has sent Rs.500 to your A/c": a debit verb that means money came in.
    private static let SENT_TO_YOU = Rx(#"\b(?:sent|transferred|paid)\s+(?:rs\.?|inr|₹)?\s*[:.]?\s*[\d,]+(?:\.\d+)?\s+to your\b"#, ignoreCase: true)
    private static let FUTURE_BACK = Rx(#"will be (?:reversed|refunded|credited)(?: back)?"#)

    private static let NUM = Amounts.NUM
    private static let VERB_AMOUNT = Rx(#"(?:debited|credited|spent|withdrawn|sent|paid)\s+(?:by|for|with|of)?\s*"# + NUM, ignoreCase: true)
    private static let BALANCE = Rx(#"(?:avl|avbl|available|aval|clr|clear|total)?\.?\s*bal(?:ance)?\.?\s*(?:is|:|-)?\s*(?:rs\.?|inr|₹)?\s*:?\s*"# + NUM, ignoreCase: true)

    private static let REF_PATTERNS = [
        Rx(#"upi\s*ref(?:erence)?\.?\s*(?:no\.?|number)?\s*[:\-]?\s*(\d{9,})"#, ignoreCase: true),
        Rx(#"\bUPI[/:]\s*P2[AM]/(\d{9,})"#, ignoreCase: true),
        Rx(#"\bUPI/(?:DR|CR|REVERSAL)/(\d{9,})"#, ignoreCase: true),
        Rx(#"\bupi\s+(\d{12})\b"#, ignoreCase: true),
        Rx(#"\bUPI[/:]\s*(\d{12})\b"#, ignoreCase: true),
        Rx(#"\(UPI\s*(?:ref)?\s*[:\-]?\s*(\d{9,})\)"#, ignoreCase: true),
        Rx(#"\b(?:rrn|utr)\s*(?:no\.?)?\s*[:\-]?\s*([A-Z0-9]{9,})"#, ignoreCase: true),
        Rx(#"\bref(?:\.|erence)?\s*(?:no\.?|num(?:ber)?|id)?\s*[:\-]?\s*(\d{6,})"#, ignoreCase: true),
        Rx(#"\btxn\s*(?:id|no\.?)\s*[:\-]?\s*([A-Z0-9]{8,})"#, ignoreCase: true),
    ]

    private static let ACCOUNT_PATTERNS = [
        Rx(#"\bcard\s*(?:no\.?)?\s*(?:ending|ending with|ending in)?\s*[:\-]?\s*[x*]*\s*(\d{4})\b"#, ignoreCase: true),
        Rx(#"\b(?:a/c|acct|account|ac)\.?\s*(?:no\.?)?\s*[:\-]?\s*[x*.]*\s*(\d{3,6})\b"#, ignoreCase: true),
        Rx(#"\b(?:a/c|acct|account|ac)\.?\s*(?:no\.?)?\s*[:\-]?\s*\d{0,4}[x*]+\s*(\d{3,6})\b"#, ignoreCase: true),
        Rx(#"\bbank\s+[x*]{2,}(\d{3,6})\b"#, ignoreCase: true),
    ]

    private static let COUNTERPARTY_PATTERNS = [
        Rx(#"\bUPI[/:]\s*P2[AM]/\d+/([A-Za-z0-9 &.@_\-]+?)(?:\s+(?:not you|on|ref)|[/.,]|$)"#, ignoreCase: true),
        Rx(#"\bUPI/(?:DR|CR)/\d+/([^/]+?)/"#, ignoreCase: true),
        // A UPI handle is almost always the other side (an email domain has a dot after it).
        Rx(#"\b([\w.\-]+@[A-Za-z][A-Za-z0-9]+)\b(?!\.[A-Za-z])"#, ignoreCase: true),
        Rx(#"\bNEFT\s*Cr-[A-Z0-9]{11}-([^\-]+?)-"#, ignoreCase: true),
        Rx(#"\b(?:trf|transfer) (?:to|from)\s+([A-Za-z0-9 &.\-]+?)(?:\s+(?:ref\w*|on|upi)\b|[.,]|$)"#, ignoreCase: true),
        Rx(#";\s*([A-Za-z0-9 &.\-]+?)\s+credited"#, ignoreCase: true),
        Rx(#"\bTo\s+([A-Za-z0-9 &.\-]+?)\s+On\b"#, ignoreCase: true),
        Rx(#"\binfo:?\s*([A-Za-z0-9 *&\-]+?)(?:[.,]|\s+avl\b|$)"#, ignoreCase: true),
        Rx(#"\bat\s+([A-Za-z0-9 &.*_\-]+?)(?:\s+(?:on|via|ref|txn|for|using|with|in)\b|[.,]|$)"#, ignoreCase: true),
        Rx(#"\bon\s+([A-Za-z][\w &*.\-]{1,38}?)\.?\s+(?:avl|available)\b"#, ignoreCase: true),
        Rx(#"\b(?:IST|hrs)\s+([A-Za-z][\w &*.\-]{1,38}?)\s+(?:avl|available)\b"#, ignoreCase: true),
        Rx(#"\btowards\s+(?:UPI/|NEFT/|IMPS/)?([A-Za-z0-9 &.\-]+?)(?:[.,]|\s+(?:on|total|new|avl)\b|$)"#, ignoreCase: true),
        Rx(#"\b(?:from|by)\s+([A-Za-z0-9 &.\-]+?)(?:\s+(?:on|ref|via|upi|in)\b|[.(,]|$)"#, ignoreCase: true),
    ]

    private static let FAILED = Rx(#"failed|declined|unsuccessful|could not be processed"#)
    private static let BAL_WORD = Rx(#"\bbal(?:ance)?\b"#)
    private static let BILL_RECEIVED = Rx(#"payment (?:of .{0,25})?(?:has been )?received.{0,40}credit card|received (?:your )?payment.{0,60}credit card|credit card.{0,60}payment.{0,20}received|thank you for (?:the )?payment"#)
    private static let ATM = Rx(#"\batm\b|cash withdraw|withdrawn"#)
    private static let WALLET = Rx(#"added to (?:your )?[\w ]{0,20}(?:wallet|balance)|wallet (?:top ?up|load)|add money"#)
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
        let limitMatch = LIMIT.find(text)
        let firstInr = Amounts.CURRENCY_AMOUNT.find(text)?.range.location ?? Int.max
        if let f = FOREIGN_AMOUNT.find(text) {
            let inLimit = limitMatch.map { firstInr >= $0.range.location && firstInr < $0.range.location + $0.range.length } ?? false
            if f.range.location < firstInr || inLimit { return .unparsed("foreign currency") }
        }
        guard let amount = firstAmountOutside(text, exclude: [balanceMatch?.range, limitMatch?.range].compactMap { $0 }) else {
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
        if SENT_TO_YOU.contains(text) { direction = .CREDIT }
        // "will be reversed / refunded" is a promise: the money hasn't come back yet.
        let settled = FUTURE_BACK.replace(lower, with: "")

        let kind: Kind
        if failedWords && !settled.contains("revers") && !settled.contains("refund") { kind = .FAILED }
        else if settled.contains("revers") { kind = .REVERSAL }
        else if settled.contains("refund") { kind = .REFUND }
        else if lower.contains("cashback") && direction == .CREDIT { kind = .CASHBACK }
        else if BILL_RECEIVED.contains(lower) { kind = .BILL_PAYMENT }
        else if ATM.contains(lower) { kind = .CASH_WITHDRAWAL }
        else if WALLET.contains(lower) && !lower.contains("meal") { kind = .WALLET_TOPUP }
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

    // MARK: helpers for the on-device AI validator (docs/specs/on-device-ai.md)

    /// OTP, promo, collect request, due / reminder, statement of dues, or a balance-only alert:
    /// never a transaction, whatever a model says.
    static func isNonTransaction(_ body: String) -> Bool {
        let text = body.collapseSpaces()
        if IGNORE_PATTERNS.contains(where: { $0.contains(text) }) { return true }
        let lower = text.lowercased()
        return !DEBIT_WORDS.contains(text) && !CREDIT_WORDS.contains(text) && !FAILED.contains(lower) && BAL_WORD.contains(lower)
    }

    /// The direction an explicit word gives (the first of debited / credited / spent / received /
    /// Dr / Cr …), as the parser reads it; nil when the text has none.
    static func explicitDirection(_ body: String) -> Direction? {
        let text = body.collapseSpaces()
        if SENT_TO_YOU.contains(text) { return .CREDIT }
        let d = DEBIT_WORDS.find(text)?.start ?? Int.max
        let c = CREDIT_WORDS.find(text)?.start ?? Int.max
        if d == Int.max && c == Int.max { return nil }
        return d <= c ? .DEBIT : .CREDIT
    }

    /// INR amounts written in the text (currency-marked, or right after a debit/credit verb), in
    /// paise. Balance and card-limit figures are left out; so is everything in a foreign-currency
    /// message before its first INR figure.
    static func inrAmounts(_ body: String) -> Set<Int64> {
        let text = body.collapseSpaces()
        let exclude = [BALANCE.find(text)?.range, LIMIT.find(text)?.range].compactMap { $0 }
        func ok(_ r: NSRange) -> Bool { !exclude.contains { r.location >= $0.location && r.location < $0.location + $0.length } }
        var out = Set<Int64>()
        for (i, rx) in [Amounts.CURRENCY_AMOUNT, VERB_AMOUNT, Amounts.AMOUNT_THEN_CURRENCY].enumerated() {
            for m in rx.findAll(text) where ok(m.range) {
                // "USD 11.80 spent": the number after a verb in a foreign-currency message isn't INR.
                if i == 1, let f = FOREIGN_AMOUNT.find(text), f.range.location < m.range.location + m.range.length { continue }
                if let p = Amounts.toPaise(m.g(1)), p > 0 { out.insert(p) }
            }
        }
        return out
    }

    static func balance(_ body: String) -> Int64? { BALANCE.find(body.collapseSpaces()).flatMap { Amounts.toPaise($0.g(1)) } }
    static func ref(_ body: String) -> String? { REF_PATTERNS.lazy.compactMap { $0.find(body.collapseSpaces())?.g(1) }.first?.uppercased() }

    private static func firstAmountOutside(_ text: String, exclude: [NSRange]) -> Int64? {
        func ok(_ r: NSRange) -> Bool {
            !exclude.contains { r.location >= $0.location && r.location < $0.location + $0.length }
        }
        if let m = Amounts.CURRENCY_AMOUNT.findAll(text).first(where: { ok($0.range) }) { return Amounts.toPaise(m.g(1)) }
        if let m = VERB_AMOUNT.findAll(text).first(where: { ok($0.range) }) { return Amounts.toPaise(m.g(1)) }
        if let m = Amounts.AMOUNT_THEN_CURRENCY.findAll(text).first(where: { ok($0.range) }) { return Amounts.toPaise(m.g(1)) }
        return nil
    }

    private static let NOT_A_NAME = Rx(#"^(?:your|you|a/?c|acct|account|card|bank|upi|the|ur|rs\.?|inr|vpa|atm|imps|neft|rtgs|nach|ecs|net ?banking|mobile ?banking|\d+.*)$"#, ignoreCase: true)
    private static let ACCOUNTISH = Rx(#"\b(?:a/c|acct|account|card)\b|[x*]{2,}\d|\bac\s*x\d|^(?:rs|inr)\.?\s*\d|^(?:reversal|refund|your|the)\b"#, ignoreCase: true)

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
