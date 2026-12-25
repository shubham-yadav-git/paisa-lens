import Foundation

/// Raw values match the Android enum names (backups use them).
enum CardEventType: String, Codable, CaseIterable { case STATEMENT, LIMIT, CREDIT_LIMIT }

/// A credit-card fact read from an SMS: a statement (total / minimum due, due date), an
/// available-limit snapshot or a new total credit limit. Stored in `card_events`.
struct CardEvent: Codable, Equatable, Identifiable {
    var id: Int64 = 0
    var cardLast4: String
    var issuer: String
    var type: CardEventType
    /// STATEMENT: total due. LIMIT: available limit. CREDIT_LIMIT: total credit limit.
    var amountPaise: Int64
    var minDuePaise: Int64? = nil
    /// Days since 1970-01-01 (LocalDate.toEpochDay on Android).
    var dueDate: Int64? = nil
    var timestamp: Int64
    var rawHash: String
}

/// Reads credit-card statement and limit alerts. Runs on every message next to SmsParser and does
/// not replace it: statements stay ignored by SmsParser, and a spend alert can be both a transaction
/// (SmsParser) and a limit snapshot (here).
enum CardAlerts {
    private static let NUM = Amounts.NUM
    private static let CUR = #"(?:rs\.?|inr|₹)\s*[:.]?\s*"#

    private static let OTP = Rx(#"\botp\b|one[ -]time password|verification code"#, ignoreCase: true)
    /// Promotions. A statement with a total and a card number may still carry a pay link, so these
    /// only block limit messages.
    private static let PROMO = Rx(#"apply now|pre-?approved|eligible for|bit\.ly"#, ignoreCase: true)
    private static let CARD = Rx(#"\bcard\b|\bcc\b"#, ignoreCase: true)
    private static let DEBIT_CARD = Rx(#"\bdebit\s*card\b|\bmeal\b|\bwallet\b|\bforex\b|\bprepaid\b"#, ignoreCase: true)
    private static let CREDIT_CARD = Rx(#"\bcredit\s*card\b"#, ignoreCase: true)
    private static let BANK_ACCOUNT = Rx(#"\b(?:a/c|acct|account)\b"#, ignoreCase: true)

    private static let LAST4 = [
        Rx(#"\b(?:card|cc)\b\s*(?:no\.?|number)?\s*(?:ending(?:\s+(?:with|in))?)?\s*[:\-]?\s*(?:\d{0,6}[x*]+\s*)?(\d{4})\b"#, ignoreCase: true),
        Rx(#"\bending(?:\s+(?:with|in))?\s*[:\-]?\s*(?:[x*]+\s*)?(\d{4})\b"#, ignoreCase: true),
        Rx(#"[x*]{2,}(\d{4})\b"#, ignoreCase: true),
    ]

    // Statements
    private static let STATEMENT_WORDS = Rx(#"statement|is due|due by|due date"#, ignoreCase: true)
    /// Standing instructions and subscriptions also say "is due"; they are not a card statement.
    private static let MANDATE = Rx(#"e-?mandate|standing instruction|\bsi\b|auto-?pay|subscription|will be debited"#, ignoreCase: true)
    private static let TOTAL = Rx(#"\btotal\s+(?:(?:amount|amt)\.?\s+)?(?:due|of)?\s*(?:is)?\s*[:\-]?\s*"# + CUR + NUM, ignoreCase: true)
    private static let IS_DUE = Rx(CUR + NUM + #"\s+is\s+due\b"#, ignoreCase: true)
    private static let MIN = Rx(#"\bmin(?:imum)?\.?\s+(?:(?:amount|amt)\.?\s+)?(?:due|of)?\s*(?:is)?\s*[:\-]?\s*"# + CUR + NUM, ignoreCase: true)
    private static let DUE_WORD = Rx(#"\bdue\b"#, ignoreCase: true)

    // Limits
    private static let AVAILABLE = Rx(#"(?:avl|avbl|available|aval)\.?\s*(?:credit\s*)?(?:lmt|limit)\s*(?:is)?\s*[:\-]?\s*(?:rs\.?|inr|₹)?\s*[:.]?\s*"# + NUM, ignoreCase: true)
    private static let INCREASED = Rx(#"\blimit\s+(?:has\s+been\s+|is\s+|was\s+)?(?:increased|enhanced|revised|upgraded)\s+to\s*(?:rs\.?|inr|₹)?\s*[:.]?\s*"# + NUM, ignoreCase: true)

    // Due dates: 30-AUG-26, 12 Jan 2027, 15-Jan-27 / 05/01/2027, 08-01-2027 (day first).
    private static let DATE_NAMED = Rx(#"\b(\d{1,2})[\- /]?([A-Za-z]{3,9})[\- /,]+(\d{4}|\d{2})\b"#)
    private static let DATE_NUMERIC = Rx(#"\b(\d{1,2})[/\-](\d{1,2})[/\-](\d{4}|\d{2})\b"#)
    private static let MONTHS = ["january", "february", "march", "april", "may", "june", "july", "august", "september", "october", "november", "december"]

    static func parse(sender: String, body: String, timestamp: Int64) -> CardEvent? {
        if !SmsParser.isBusinessSender(sender) { return nil }
        let text = body.collapseSpaces()
        if OTP.contains(text) || !CARD.contains(text) { return nil }
        // "Pay via UPI / Debit Card" in a credit-card statement is fine; a debit or meal card alone isn't.
        if DEBIT_CARD.contains(text) && !CREDIT_CARD.contains(text) { return nil }
        guard let last4 = LAST4.lazy.compactMap({ $0.find(text)?.g(1) }).first else { return nil }
        let s = sender.trimmed.uppercased()
        let issuer = issuerName(sender: s, body: text)
        func event(_ type: CardEventType, _ amount: Int64, min: Int64? = nil, due: Int64? = nil) -> CardEvent {
            CardEvent(cardLast4: last4, issuer: issuer, type: type, amountPaise: amount, minDuePaise: min, dueDate: due,
                      timestamp: timestamp, rawHash: rawHashOf(.SMS, s, timestamp, body))
        }

        if STATEMENT_WORDS.contains(text) && !(MANDATE.contains(text) && !text.lowercased().contains("statement")),
           let total = (TOTAL.find(text) ?? IS_DUE.find(text)).flatMap({ Amounts.toPaise($0.g(1)) }) {
            let min = MIN.find(text).flatMap { Amounts.toPaise($0.g(1)) } ?? (total == 0 ? 0 : nil)
            let from = DUE_WORD.find(text)?.start ?? 0
            let due = dueDate(in: text, from: from) ?? (from > 0 ? dueDate(in: text, from: 0) : nil)
            return event(.STATEMENT, total, min: min, due: due)
        }
        if PROMO.contains(text) { return nil }
        if let m = INCREASED.find(text), let v = Amounts.toPaise(m.g(1)) {
            return event(.CREDIT_LIMIT, v)
        }
        if let m = AVAILABLE.find(text), let v = Amounts.toPaise(m.g(1)) {
            // An account alert that mentions a card isn't a credit card.
            if BANK_ACCOUNT.contains(text) && !CREDIT_CARD.contains(text) { return nil }
            return event(.LIMIT, v)
        }
        return nil
    }

    /// Issuer from the sender (spec mapping); for messages without a sender, from the text.
    static let UNKNOWN_ISSUER = "Card"

    static func issuerName(sender: String, body: String) -> String {
        let fromText = Banks.guess(fromText: body)
        if sender == SmsParser.UNKNOWN_SENDER || sender == SmsParser.PASTE_SENDER { return fromText ?? UNKNOWN_ISSUER }
        return Banks.name(sender: sender)
    }

    /// First complete date at or after UTF-16 offset `from`, as an epoch day.
    static func dueDate(in text: String, from: Int) -> Int64? {
        var best: (Int, Int64)? = nil
        for m in DATE_NAMED.findAll(text) where m.start >= from {
            let mon = m.g(2).lowercased()
            guard mon.count >= 3, let mi = MONTHS.firstIndex(where: { $0.hasPrefix(mon) }),
                  let d = Int(m.g(1)), let y = Int(m.g(3)), let day = EpochDay.validated(year: fullYear(y), month: mi + 1, day: d) else { continue }
            if best == nil || m.start < best!.0 { best = (m.start, day) }
            break
        }
        for m in DATE_NUMERIC.findAll(text) where m.start >= from {
            guard let d = Int(m.g(1)), let mo = Int(m.g(2)), let y = Int(m.g(3)),
                  let day = EpochDay.validated(year: fullYear(y), month: mo, day: d) else { continue }
            if best == nil || m.start < best!.0 { best = (m.start, day) }
            break
        }
        return best?.1
    }

    private static func fullYear(_ y: Int) -> Int { y < 100 ? 2000 + y : y }
}

/// Calendar days since 1970-01-01, computed without Foundation calendars (same as java.time).
enum EpochDay {
    static func of(year: Int, month: Int, day: Int) -> Int64 {
        // Howard Hinnant's days_from_civil.
        let y = Int64(month <= 2 ? year - 1 : year)
        let era = (y >= 0 ? y : y - 399) / 400
        let yoe = y - era * 400
        let m = Int64(month)
        let doy = (153 * (m + (m > 2 ? -3 : 9)) + 2) / 5 + Int64(day) - 1
        let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        return era * 146_097 + doe - 719_468
    }

    static func civil(_ z0: Int64) -> (year: Int, month: Int, day: Int) {
        let z = z0 + 719_468
        let era = (z >= 0 ? z : z - 146_096) / 146_097
        let doe = z - era * 146_097
        let yoe = (doe - doe / 1460 + doe / 36524 - doe / 146_096) / 365
        let y = yoe + era * 400
        let doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
        let mp = (5 * doy + 2) / 153
        let d = doy - (153 * mp + 2) / 5 + 1
        let m = mp < 10 ? mp + 3 : mp - 9
        return (Int(m <= 2 ? y + 1 : y), Int(m), Int(d))
    }

    static func validated(year: Int, month: Int, day: Int) -> Int64? {
        guard (1...12).contains(month), day >= 1, year >= 1970, year <= 2200 else { return nil }
        let e = of(year: year, month: month, day: day)
        let c = civil(e)
        return (c.month == month && c.day == day) ? e : nil
    }

    /// The local calendar day of an instant.
    static func from(ms: Int64, zone: TimeZone) -> Int64 {
        var cal = Calendar(identifier: .gregorian); cal.timeZone = zone
        let c = cal.dateComponents([.year, .month, .day], from: Clock.date(ms))
        return of(year: c.year!, month: c.month!, day: c.day!)
    }

    /// `hour`:00 local time on that day, in epoch ms.
    static func ms(_ day: Int64, hour: Int = 0, zone: TimeZone) -> Int64 {
        var cal = Calendar(identifier: .gregorian); cal.timeZone = zone
        let c = civil(day)
        return Clock.ms(cal.date(from: DateComponents(year: c.year, month: c.month, day: c.day, hour: hour))!)
    }

    static func components(_ day: Int64, hour: Int) -> DateComponents {
        let c = civil(day)
        return DateComponents(year: c.year, month: c.month, day: c.day, hour: hour, minute: 0)
    }
}
