import Foundation

/// Google Pay statement PDFs (the Kotlin twin is GooglePayReader.kt: same rules, same row text).
///
/// A transaction starts at a line beginning with a date and runs to the next one. It may arrive one field
/// per line, regrouped by position, or all on one line. Each field that is recognised (date, time, id,
/// amount, own account) is cut out of the text, so its digits can't be read a second time as something else.
///
/// Patterns use [0-9] and literal spaces, never \d or \s: Java, Android's ICU and NSRegularExpression
/// disagree about what those match. `clean` turns every odd space into a plain one first.
/// Ranges are UTF-16 ranges, as in Kotlin.
enum GooglePayReader {

    static let READER = "gpay"
    private static let CUT = "\u{1}"
    private static func rx(_ p: String) -> Rx { Rx(p, ignoreCase: true) }

    private static let MONTH = "(?:Jan(?:uary)?|Feb(?:ruary)?|Mar(?:ch)?|Apr(?:il)?|May|June?|July?|Aug(?:ust)?|Sep(?:t(?:ember)?)?|Oct(?:ober)?|Nov(?:ember)?|Dec(?:ember)?)"
    private static let DATE = #"(?<![0-9])(?:[0-9]{1,2}[ \-]?"# + MONTH + #"\.?,?[ \-]?[0-9]{4}|"# + MONTH + #"\.? ?[0-9]{1,2}, ?[0-9]{4}|[0-9]{1,2}/[0-9]{1,2}/[0-9]{4}|[0-9]{1,2}-[0-9]{1,2}-[0-9]{4}|[0-9]{4}-[0-9]{2}-[0-9]{2})(?![0-9])"#
    // Case-sensitive on purpose: "8:21 Amit" is not a.m., "08:21PMPaid" (spaces lost) is p.m.
    private static let CLOCK = #"(?<![0-9:])(?:[01]?[0-9]|2[0-3]):[0-5][0-9](?::[0-5][0-9])?(?: ?[AaPp]\.?[Mm]\.?(?![a-z]))?(?![0-9])"#
    private static let TIME = Rx(CLOCK)
    private static let TIME_PARTS = Rx("([0-9]{1,2}):([0-9]{2})(?::[0-9]{2})?(?: ?([AaPp]))?")
    private static let PURE_TIME = Rx("^" + CLOCK + "$")
    private static let DATE_RX = rx(DATE)
    private static let ANCHOR = rx("^(?:" + CLOCK + #"[ ,|\-]*)?"# + DATE)
    private static let PERIOD = rx(DATE + " ?(?:-|–|—|to) ?" + DATE)
    private static let DANGLING_PERIOD = rx("^" + DATE + " ?(?:-|–|—|to)$")
    private static let ONLY_DATE = rx("^" + DATE + "$")
    private static let DASH = rx("^(?:-|–|—|to)$")

    private static let PAGE = rx("(?<![A-Za-z])Page ?[0-9]{1,3} ?(?:of|/) ?[0-9]{1,3}(?![0-9])")
    private static let TITLE = rx("^Transaction ?statement(?: ?period)?$")
    private static let COLUMNS = rx("^(?:Date ?(?:&|and) ?time.*|Date .*Amount|Transaction ?details(?: ?Amount)?|Amount)$")
    private static let NOTE = rx("^Note ?: ?(?:This|The) ?statement")
    private static let NOTE_TAIL = rx(#"^received\. Any payments"#)
    private static let EMAIL = rx(#"[A-Za-z0-9._%+\-]+@[A-Za-z0-9\-]+\.[A-Za-z]{2,}"#)
    private static let PHONE = Rx(#"^(?:\+91[ \-]?)?[6-9][0-9]{9}$"#)

    private static let NUM = #"(?:[0-9]{1,3}(?:,[0-9]{2,3})+|[0-9]+)(?:\. ?[0-9]{1,2})?"#
    private static let SIGN = #"[+\-−–]"#
    // ₹ and its spellings; then what the glyph turns into when the font can't be read.
    private static let MARKED = rx("(" + SIGN + ")? ?(?:₹|₨|(?<![A-Za-z])(?:Rs\\.?|INR)) ?(" + SIGN + ")? ?(" + NUM + ")(?![0-9]|,[0-9])")
    private static let GLYPH = Rx("(" + SIGN + ")? ?(?<![A-Za-z])(?:`|Ò|\u{FFFD}|\\?) ?(" + SIGN + ")? ?(" + NUM + ")(?![0-9A-Za-z]|,[0-9])")
    private static let BARE = Rx("^(" + SIGN + ")? ?(" + NUM + ")$")
    private static let TRAILING = Rx("(?<= )(" + SIGN + ")? ?(" + NUM + ")$")

    private static let ID_WORDS = #"(?:Transaction ?ID|Txn ?ID|Ref(?:erence)?\.?(?: ?(?:No|Number))?\.?|UTR(?: ?(?:No|Number))?\.?)"#
    private static let ID_LABEL = rx("(?:(?<![A-Za-z])(?:Google ?)?|UPI ?)(?:UPI ?)?" + ID_WORDS + "(?![a-z])")
    private static let TRANSACTION_LABEL = rx("(?:Transaction|Txn) ?ID")
    private static let ID_VALUE = Rx(#"^ ?[.:#\-]{0,2} ?([0-9]{9,}|[A-Za-z0-9_\-]{6,})"#)
    private static let ID_ALONE = Rx(#"^[.:#]? ?([A-Za-z0-9_\-]{6,})$"#)

    private enum Phrase: CaseIterable {
        case selfTo, selfFrom, refund, received, cashback, sent, paid, via

        var lead: String {
            switch self {
            case .selfTo: return "Self transfer to"
            case .selfFrom: return "Self transfer from"
            case .refund: return "Refund from"
            case .received: return "Received from"
            case .cashback: return "Cashback from"
            case .sent: return "Sent to"
            case .paid: return "Paid to"
            case .via: return "Paid via"
            }
        }
        var direction: Direction {
            switch self {
            case .selfFrom, .refund, .received, .cashback: return .CREDIT
            default: return .DEBIT
            }
        }
        var pattern: Rx { Self.patterns[self]! }
        private static let patterns: [Phrase: Rx] = [
            .selfTo: rx(#"^Self[ \-]?transfer ?to"#),
            .selfFrom: rx(#"^Self[ \-]?transfer ?from"#),
            .refund: rx("^Refund(?:ed)?(?: ?received)? ?(?:from|by)"),
            .received: rx("^(?:Money ?)?Received ?from"),
            .cashback: rx(#"^(?:Cash ?back|Rewards?)(?: ?received)?(?: ?from|(?=$|[ :\-(]))"#),
            .sent: rx("^(?:Money ?)?Sent ?to"),
            .paid: rx("^(?:Paid|Payment) ?to"),
            .via: rx("^Paid ?via"),
        ]
        /// Wins over a later "Paid to <bank> 2459", which on these rows is the user's own account.
        var overrides: Bool { self == .selfTo || self == .selfFrom || self == .refund || self == .received }
        var isSelf: Bool { self == .selfTo || self == .selfFrom }
    }

    private static let OWN = rx("^(?:Paid ?by|Paid ?via|Paid ?to|Debited ?from|Credited ?to|Received ?in)")
    private static let OWN_DIGITS = rx(#"^ ?:? ?(.*?)[ \-]?(?:[Xx*•]{2,}[ \-]?)?(?<![0-9,.])[0-9]*([0-9]{4})(?![0-9]|[,.][0-9])"#)
    private static let NO_ACCOUNT_BANK = rx("wallet|balance|UPI ?Lite")
    private static let STATUS_WORD = "(?:Failed|Pending|Declined|Cancelled|Canceled|Expired|Reversed)"
    private static let STATUS_ALONE = rx("^(?:Status ?:? ?)?(?:(?:Payment|Transaction) )?" + STATUS_WORD + "(?: payment| transaction)?$")
    private static let STATUS_SENTENCE = rx("^(?:This )?(?:Payment|Transaction) (?:has )?" + STATUS_WORD + "(?![a-z])")
    private static let STATUS_BRACKET = rx(#"[(\[](?:Payment |Transaction )?"# + STATUS_WORD + #"[)\]]"#)
    private static let STATUS_LAST = Rx("[^ ] (?:Failed|Pending|Declined|Cancelled|Canceled|Expired|Reversed|FAILED|PENDING)$")
    private static let SELF_TARGET = Rx("(?:[Xx*•]{2,})?(?<![0-9])([0-9]{4})$")
    private static let BILL_SUFFIX = rx(#" ?\((?:Bill ?payment|Recharge|Mobile recharge)(?: ?/ ?(?:Bill ?payment|Recharge))?\)$"#)
    private static let CASHBACK_PARTY = rx("cash ?back|(?<![a-z])rewards?(?![a-z])")

    /// Drops invisible characters, turns every kind of space into one plain space, trims.
    static func clean(_ line: String) -> String {
        var out = String.UnicodeScalarView()
        var space = false
        for c in line.unicodeScalars {
            switch c.value {
            case 0xAD, 0x200B...0x200F, 0x202A...0x202E, 0x2060...0x2064, 0xFEFF, 1:
                continue
            case 0x20, 9...13, 0x85, 0xA0, 0x1680, 0x2000...0x200A, 0x2028, 0x2029, 0x202F, 0x205F, 0x3000:
                space = !out.isEmpty
            default:
                if space { out.append(" "); space = false }
                out.append(c)
            }
        }
        return String(out)
    }

    // MARK: string helpers (UTF-16 ranges, literal matching)

    private static func sub(_ s: String, from: Int) -> String { (s as NSString).substring(from: from) }
    private static func sub(_ s: String, to: Int) -> String { (s as NSString).substring(to: to) }
    private static func replacing(_ s: String, _ range: NSRange, with: String) -> String { (s as NSString).replacingCharacters(in: range, with: with) }
    private static func index(_ s: String, of part: String, last: Bool = false) -> Int {
        (s as NSString).range(of: part, options: last ? [.literal, .backwards] : [.literal]).location
    }
    private static func trim(_ s: String, _ chars: String) -> String { s.trimmingCharacters(in: CharacterSet(charactersIn: chars)) }
    private static func end(_ m: Rx.Match) -> Int { m.range.location + m.range.length }
    private static func hasLetter(_ s: String) -> Bool {
        s.unicodeScalars.contains {
            switch $0.properties.generalCategory {
            case .uppercaseLetter, .lowercaseLetter, .titlecaseLetter, .modifierLetter, .otherLetter: return true
            default: return false
            }
        }
    }

    // MARK: page furniture and blocks

    private struct Layout { let blocks: [[String]]; let header: [String] }

    private static func startsWithPhrase(_ s: String) -> Bool { Phrase.allCases.contains { $0.pattern.contains(s) } }

    private static func withoutDateTime(_ line: String) -> String {
        var l = line
        if let d = DATE_RX.find(l) { l = replacing(l, d.range, with: "") }
        return trim(TIME.replace(l, with: ""), " ,|-")
    }

    private static func isPeriodLine(_ l: String) -> Bool { PERIOD.contains(l) || DANGLING_PERIOD.contains(l) }

    private static func layout(_ lines: [String]) -> Layout {
        let firstColumns = lines.firstIndex { COLUMNS.contains($0) } ?? -1
        // A dated payment above the first column header means that header isn't where the table starts.
        // (The two ends of a period printed on separate lines, "01 June 2026" "-" "30 June 2026", are not one.)
        let rowAbove = firstColumns > 0 && (0..<firstColumns).contains { i in
            ANCHOR.contains(lines[i]) && !isPeriodLine(lines[i])
                && !DASH.contains(i > 0 ? lines[i - 1] : "") && !DASH.contains(i + 1 < lines.count ? lines[i + 1] : "")
        }
        let start = firstColumns < 0 || rowAbove ? 0 : firstColumns + 1
        // Page-one title lines (owner name, phone, email) are repeated on later pages. Never an amount, date or time.
        let repeated = Set(lines.prefix(start).filter { l in
            hasLetter(l) && !MARKED.contains(l) && !GLYPH.contains(l) && !DATE_RX.contains(l) && !TIME.contains(l) && !startsWithPhrase(l) && !BARE.contains(l)
        })

        var body: [String] = []
        var note = false
        var periodOpen = false
        for raw in lines.dropFirst(start) {
            var line = raw
            if periodOpen { periodOpen = false; if ONLY_DATE.contains(line) { continue } }
            if DANGLING_PERIOD.contains(line) { periodOpen = true; continue }
            if PERIOD.contains(line) { continue }
            if let page = PAGE.find(line) { note = false; line = replacing(line, page.range, with: "").trimmed }
            if TITLE.contains(line) || COLUMNS.contains(line) { note = false; continue }
            if NOTE.contains(line) { note = true; continue }
            if note { if ANCHOR.contains(line) { note = false } else { continue } }
            if line.isEmpty || NOTE_TAIL.contains(line) || repeated.contains(line) || PHONE.contains(line) { continue }
            if EMAIL.contains(line) && !ANCHOR.contains(line) && !startsWithPhrase(line) { continue }
            body.append(line)
        }

        let anchors = body.indices.filter { ANCHOR.contains(body[$0]) }
        // Some layouts print the time above the date: decided once, from the first row.
        let timeFirst = !anchors.isEmpty && anchors[0] > 0 && PURE_TIME.contains(body[anchors[0] - 1])
        let starts = anchors.map { timeFirst && $0 > 0 && PURE_TIME.contains(body[$0 - 1]) ? $0 - 1 : $0 }
        let blocks = starts.indices.map { i in Array(body[starts[i]..<(i + 1 < starts.count ? starts[i + 1] : body.count)]) }
        let firstRow = lines.firstIndex { ANCHOR.contains($0) && !isPeriodLine($0) }
        let headerEnd = start > 0 ? start : (firstRow ?? lines.count)
        return Layout(blocks: blocks, header: Array(lines.prefix(headerEnd)))
    }

    // MARK: header totals

    private static let TOTAL_LABEL = rx("(?<![A-Za-z])(Sent|Received)(?![A-Za-z])")
    private static let TOTAL_FILLER = rx(#"Transaction ?statement ?period|(?<![A-Za-z])(?:Total|Money|Amount)(?![A-Za-z])|[|,():&+\-−–]"#)
    private static let TOTAL_AMOUNT = rx("(?:₹|₨|`|Ò|\u{FFFD}|\\?|(?<![A-Za-z])(?:Rs\\.?|INR))? ?(" + NUM + ")")

    /// "Sent ₹X" / "Received ₹Y" above the table, in any of the ways the two columns get extracted.
    private static func totals(_ header: [String]) -> (sent: Int64?, received: Int64?) {
        var sent: Int64? = nil, received: Int64? = nil
        var waiting: [Bool] = [] // true = sent
        for line in header {
            let period = PERIOD.contains(line)
            var rest = PERIOD.replace(line, with: " ")
            let labels = TOTAL_LABEL.findAll(rest).map { $0.g(0).lowercased() == "sent" }
            rest = TOTAL_LABEL.replace(rest, with: " ")
            let amounts: [Int64] = TOTAL_AMOUNT.findAll(rest).compactMap { m in
                let n = m.g(1)
                return n.utf16Count > 8 && !n.contains(",") ? nil : Amounts.toPaise(n)
            }
            rest = TOTAL_FILLER.replace(TOTAL_AMOUNT.replace(rest, with: " "), with: " ")
            if !rest.trimmed.isEmpty { continue } // prose, a name, a phone number with an email
            waiting += labels
            if period && waiting.isEmpty && amounts.count == 2 { waiting = [true, false] }
            for a in amounts {
                if waiting.isEmpty { break }
                if waiting.removeFirst() { if sent == nil { sent = a } } else if received == nil { received = a }
            }
        }
        return (sent, received)
    }

    // MARK: one transaction

    private struct Found { let line: Int; let paise: Int64; let sign: String; let range: NSRange }

    private static func paiseOf(_ number: String) -> Int64? { Amounts.toPaise(number.replacingOccurrences(of: " ", with: "")) }

    /// The first marked amount that ends its column; else the first ("Paid to Rs 10 Store ₹250" is 250).
    private static func findAmount(_ lines: [String], _ pattern: Rx) -> Found? {
        var first: Found? = nil
        for (i, l) in lines.enumerated() {
            for m in pattern.findAll(l) {
                guard let p = paiseOf(m.g(3)) else { continue }
                let found = Found(line: i, paise: p, sign: m.g(1).isEmpty ? m.g(2) : m.g(1), range: m.range)
                let after = sub(l, from: end(m)).trimmingCharacters(in: CharacterSet(charactersIn: " "))
                if after.isEmpty || after.hasPrefix(CUT) { return found }
                if first == nil { first = found }
            }
        }
        return first
    }

    /// The pieces of a line between the fields cut out of it; a piece that is only punctuation is dropped.
    private static func segments(_ line: String) -> [String] {
        line.components(separatedBy: CUT).map { trim($0, " ") }.filter { !trim($0, " ,|·•").isEmpty }
    }

    private static func cut(_ lines: inout [String], _ i: Int, _ range: NSRange) { lines[i] = replacing(lines[i], range, with: CUT) }

    /// A number alone on its line, else the last word of the "Paid to" line (the amount column, currency sign lost).
    private static func findBareAmount(_ lines: [String], kindLine: Int, isSelf: Bool) -> Found? {
        var plain: (Int, String, Rx.Match)? = nil
        var grouped: (Int, String, Rx.Match)? = nil
        for (i, l) in lines.enumerated() {
            for seg in segments(l) {
                guard let m = BARE.find(trim(seg, " ,|·•")) else { continue }
                let n = m.g(2)
                if n.contains(",") || n.contains(".") { grouped = (i, seg, m) } else if n.utf16Count <= 8 { plain = (i, seg, m) }
            }
        }
        if let (i, seg, m) = grouped ?? plain {
            guard let p = paiseOf(m.g(2)) else { return nil }
            return Found(line: i, paise: p, sign: m.g(1), range: NSRange(location: index(lines[i], of: seg, last: true), length: seg.utf16Count))
        }
        if kindLine < 0 { return nil }
        guard let seg = segments(lines[kindLine]).first(where: { startsWithPhrase($0) }), let m = TRAILING.find(seg) else { return nil }
        let n = m.g(2)
        if !n.contains(",") && !n.contains(".") && n.utf16Count > 8 { return nil }
        // "Self transfer to <bank> 2459": those digits are the account, unless an amount follows them.
        if isSelf && !SELF_TARGET.contains(sub(seg, to: m.range.location).trimmed) { return nil }
        guard let p = paiseOf(n) else { return nil }
        return Found(line: kindLine, paise: p, sign: m.g(1), range: NSRange(location: index(lines[kindLine], of: seg) + m.range.location, length: m.range.length))
    }

    private struct Row {
        let day: StatementImporter.Day; let time: (Int, Int)?; let phrase: Phrase?; let direction: Direction; let amount: Int64
        let descParty: String; let party: String; let bank: String?; let account: String?; let ref: String?; let channel: Channel
    }

    private enum Outcome { case read(Row), status, unreadable(String), nothing }

    private static let WORDS = Rx("[A-Za-z]+|[0-9]+")
    private static let MONTHS = ["jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec"]

    private static func parseDay(_ s: String) -> StatementImporter.Day? {
        let w = WORDS.findAll(s).map { $0.g(0) }
        if w.count != 3 { return nil }
        func isNumber(_ t: String) -> Bool { t.first.map { "0123456789".contains($0) } ?? false }
        let (ys, ms, ds): (String, String, String)
        if !isNumber(w[0]) { (ys, ms, ds) = (w[2], w[0], w[1]) }
        else if w[0].count == 4 { (ys, ms, ds) = (w[0], w[1], w[2]) }
        else { (ys, ms, ds) = (w[2], w[1], w[0]) }
        let month: Int? = isNumber(ms) ? Int(ms) : MONTHS.firstIndex(of: String(ms.prefix(3)).lowercased()).map { $0 + 1 }
        guard let y = Int(ys), let m = month, let d = Int(ds), StatementImporter.valid(y, m, d) else { return nil }
        return StatementImporter.Day(year: y, month: m, day: d)
    }

    private static func read(_ block: [String]) -> Outcome {
        var lines = block
        guard let dateLine = lines.firstIndex(where: { ANCHOR.contains($0) }), let dateMatch = DATE_RX.find(lines[dateLine]) else { return .nothing }
        let day = parseDay(dateMatch.g(0))
        cut(&lines, dateLine, dateMatch.range)

        var time: (Int, Int)? = nil
        // "8:21 PM" wins over a bare "24:00" that may be part of a name.
        let clocks = lines.indices.compactMap { i in TIME.find(lines[i]).map { (i, $0) } }
        let clock = clocks.first { $0.1.g(0).contains(where: { $0 == "M" || $0 == "m" }) } ?? clocks.first
        if let (i, m) = clock, let p = TIME_PARTS.find(m.g(0)) {
            var h = Int(p.g(1)) ?? 0
            let ap = p.g(3).lowercased()
            if !ap.isEmpty && (1...12).contains(h) { h = h % 12 + (ap == "p" ? 12 : 0) }
            time = (h, Int(p.g(2)) ?? 0)
            cut(&lines, i, m.range)
        }

        // Ids first: their long digit runs must never look like an amount or an account.
        var hasId = [Bool](repeating: false, count: lines.count)
        var ref: String? = nil
        var refIsBank = false
        for i in lines.indices {
            var from = 0
            while let label = ID_LABEL.findAll(lines[i]).first(where: { $0.range.location >= from }) {
                let name = label.g(0).lowercased()
                let bank = !name.contains("transaction") && !name.contains("txn") || name.contains("upi")
                let after = sub(lines[i], from: end(label))
                var value: String? = nil
                var stop = end(label)
                if let v = ID_VALUE.find(after), v.g(1).contains(where: { "0123456789".contains($0) }) {
                    value = v.g(1)
                    stop += end(v)
                } else if i + 1 < lines.count && trim(after, " :.#-").isEmpty {
                    if let next = ID_ALONE.find(lines[i + 1]), next.g(1).contains(where: { "0123456789".contains($0) }) {
                        value = next.g(1); lines[i + 1] = CUT; hasId[i + 1] = true
                    }
                }
                // "UTR" or "Ref" with no number is a word in a name ("Ref Cafe"), not a label.
                if value == nil && !TRANSACTION_LABEL.contains(label.g(0)) { from = end(label); continue }
                cut(&lines, i, NSRange(location: label.range.location, length: stop - label.range.location))
                from = 0
                hasId[i] = true
                if let v = value, ref == nil || (bank && !refIsBank) { ref = v; refIsBank = bank }
            }
        }

        let marked = findAmount(lines, MARKED) ?? findAmount(lines, GLYPH)
        if let m = marked { cut(&lines, m.line, m.range) }

        // What the row is: the first phrase that starts a piece of text ("Received from" and friends win).
        var phrase: Phrase? = nil
        var kindLine = -1
        var kindSegment = ""
        for (i, l) in lines.enumerated() {
            for seg in segments(l) {
                guard let p = Phrase.allCases.first(where: { $0.pattern.contains(seg) }) else { continue }
                if phrase == nil || (p.overrides && !phrase!.overrides) { phrase = p; kindLine = i; kindSegment = seg }
            }
        }

        // The user's own account: "Paid by <bank> 3531", or "Paid to <bank> 2459" on money in.
        var hasOwn = [Bool](repeating: false, count: lines.count)
        var bank: String? = nil
        var account: String? = nil
        var instrument = ""
        for i in lines.indices {
            for seg in segments(lines[i]) {
                if i == kindLine && seg == kindSegment { continue }
                guard let key = OWN.find(seg) else { continue }
                hasOwn[i] = true
                instrument += " \(seg)"
                let rest = sub(seg, from: end(key))
                let at = index(lines[i], of: seg)
                if at == NSNotFound { continue }
                if let d = OWN_DIGITS.find(rest), !NO_ACCOUNT_BANK.contains(d.g(1)) {
                    if account == nil {
                        account = d.g(2)
                        let b = trim(d.g(1), " -:")
                        bank = b.isEmpty ? nil : b
                    }
                    cut(&lines, i, NSRange(location: at, length: end(key) + end(d)))
                } else {
                    cut(&lines, i, NSRange(location: at, length: TRAILING.find(seg)?.range.location ?? seg.utf16Count))
                }
            }
        }

        let isSelf = phrase?.isSelf ?? false
        var amount = marked
        if amount == nil {
            amount = findBareAmount(lines, kindLine: kindLine, isSelf: isSelf)
            if let a = amount {
                cut(&lines, a.line, a.range)
                if let p = phrase, a.line == kindLine { kindSegment = segments(lines[kindLine]).first { p.pattern.contains($0) } ?? kindSegment }
            }
        }

        for l in lines {
            for seg in segments(l) {
                let s = trim(seg, " -:()[].!,|·•")
                if STATUS_ALONE.contains(s) || STATUS_SENTENCE.contains(s) || STATUS_BRACKET.contains(seg) { return .status }
            }
        }
        // "Paid to X  Failed  ₹500" regrouped onto one line. Capitalised and last, so a name like "Pending Cafe" is safe.
        if phrase != nil && STATUS_LAST.contains(kindSegment) { return .status }

        if phrase == nil && amount == nil && ref == nil && account == nil { return .nothing }
        guard let day else { return .unreadable("date") }
        guard let amount, amount.paise > 0 else { return .unreadable("amount") }

        var descParty: String
        var party: String
        let direction: Direction
        if let phrase {
            direction = phrase.direction
            let lead = phrase.pattern.find(kindSegment).map { end($0) } ?? 0
            // Only spaces (and a "Paid to:" colon) come off: the name is part of the row text that is hashed.
            var first = trim(sub(kindSegment, from: lead), " |")
            if first.hasPrefix(":") { first = trim(String(first.dropFirst()), " ") }
            descParty = first
            party = first
            // A long name wraps onto the next line or two.
            var j = kindLine + 1
            while j < lines.count && j <= kindLine + 2 && !hasId[j] && !hasOwn[j] && (amount.line == kindLine || j <= amount.line) {
                let segs = segments(lines[j])
                if !segs.isEmpty {
                    if segs.count != 1 { break }
                    let s = segs[0]
                    if !hasLetter(s) || (startsWithPhrase(s) && phrase != .cashback) { break }
                    party = "\(party) \(s)".trimmed
                    if descParty.isEmpty { descParty = s }
                }
                j += 1
            }
        } else {
            if amount.sign.isEmpty { return .unreadable("kind") }
            direction = amount.sign == "+" ? .CREDIT : .DEBIT
            guard let p = lines.flatMap({ segments($0) }).first(where: { hasLetter($0) }) else { return .unreadable("kind") }
            party = p
            descParty = p
        }
        if party.isEmpty && phrase != .cashback { return .unreadable("kind") }

        let lowerInstrument = instrument.lowercased()
        let channel: Channel
        if lowerInstrument.contains("card") || (phrase == .via && party.lowercased().contains("card")) { channel = .CARD }
        else if lowerInstrument.contains("wallet") { channel = .WALLET }
        else { channel = .UPI }
        return .read(Row(day: day, time: time, phrase: phrase, direction: direction, amount: amount.paise,
                         descParty: descParty, party: party, bank: bank, account: account, ref: ref, channel: channel))
    }

    // MARK: the statement

    private static func record(_ fileName: String, _ row: Row, accountLast4: String?, zone: TimeZone) -> ParsedRecord {
        let acct = row.account ?? accountLast4
        let desc: String
        let counterparty: String
        if let phrase = row.phrase, phrase.isSelf {
            // Self transfers name the other account; "XX2459" lets the account rules link it as your own transfer.
            // A wrapped name joins in only when the account digits are on its second line.
            let full = SELF_TARGET.contains(row.descParty) || !SELF_TARGET.contains(row.party)
                ? (row.descParty.isEmpty ? row.party : row.descParty) : row.party
            let target = SELF_TARGET.find(full)
            let name = target.map { sub(full, to: $0.range.location).trimmed } ?? full
            desc = [phrase.lead, name.isEmpty ? nil : name, "XX\(target?.g(1) ?? "")"].compactMap { $0 }.joined(separator: " ")
            counterparty = desc
        } else if let phrase = row.phrase {
            desc = row.descParty.isEmpty ? "Cashback" : "\(phrase.lead) \(row.descParty)"
            let name = trim(BILL_SUFFIX.replace(row.party, with: ""), " -–·•,")
            if phrase == .via && name.lowercased().contains("card") { counterparty = "Card payment" }
            else if name.isEmpty { counterparty = "Cashback" }
            else { counterparty = prefix40(name) }
        } else {
            desc = row.descParty
            counterparty = prefix40(row.party)
        }
        let hour = row.time?.0 ?? StatementImporter.STATEMENT_HOUR
        let minute = row.time?.1 ?? 0
        var cal = Calendar(identifier: .gregorian); cal.timeZone = zone
        let day = row.day
        let ts = Clock.ms(cal.date(from: DateComponents(year: day.year, month: day.month, day: day.day, hour: hour, minute: minute))!)
        let own: String? = row.account == nil ? nil
            : [row.direction == .CREDIT ? "to" : "by", row.bank, "XX\(acct ?? "")"].compactMap { $0 }.joined(separator: " ")
        let iso = String(format: "%04d-%02d-%02d", day.year, day.month, day.day)
        let rowText = ["gpay", row.ref, "\(iso) \(String(format: "%02d:%02d", hour, minute))", desc, own,
                       "\(row.amount / 100).\(String(format: "%02d", row.amount % 100))"].compactMap { $0 }.joined(separator: " ")
        var r = StatementImporter.record(fileName: fileName, desc: desc, amount: row.amount, direction: row.direction, ts: ts,
                                         ref: row.ref, accountLast4: acct, balance: nil, rowText: rowText)
        r.channel = row.channel
        r.counterparty = counterparty
        if row.phrase == .refund { r.kind = .REFUND }
        else if row.phrase == .cashback || (row.direction == .CREDIT && CASHBACK_PARTY.contains(row.party)) { r.kind = .CASHBACK }
        return r
    }

    /// Kotlin `take(40)`: UTF-16 units.
    private static func prefix40(_ s: String) -> String { s.utf16Count <= 40 ? s : String(decoding: Array(s.utf16.prefix(40)), as: UTF16.self) }

    /// `lines` are already `clean`ed and non-empty.
    static func parse(fileName: String, lines: [String], accountLast4: String?, zone: TimeZone) -> StatementImporter.Report {
        let layout = layout(lines)
        var records: [ParsedRecord] = []
        var skippedLines: [String] = [], statusLines: [String] = []
        var reasons: [String: Int] = [:]
        var skipped = 0, status = 0
        var sent: Int64 = 0, received: Int64 = 0
        for block in layout.blocks {
            let text = block.joined(separator: "  ")
            switch read(block) {
            case .read(let row):
                records.append(record(fileName, row, accountLast4: accountLast4, zone: zone))
                // Google Pay's totals leave out self transfers, both ways.
                if !(row.phrase?.isSelf ?? false) {
                    if row.direction == .DEBIT { sent += row.amount } else { received += row.amount }
                }
            case .status: status += 1; statusLines.append(text)
            case .unreadable(let why): skipped += 1; reasons[why, default: 0] += 1; skippedLines.append(text)
            case .nothing: break
            }
        }
        let expected = totals(layout.header)
        var report = StatementImporter.Report(records: records, skippedRows: skipped, headerFound: !layout.blocks.isEmpty,
                                              skippedLines: StatementImport.capped(skippedLines))
        report.reader = READER
        report.skippedStatus = status
        report.statusLines = StatementImport.capped(statusLines)
        report.skipReasons = reasons
        report.expectedSentPaise = expected.sent
        report.expectedReceivedPaise = expected.received
        report.readSentPaise = sent
        report.readReceivedPaise = received
        return report
    }

    // MARK: detection

    private static let MENTION = rx("Google ?Pay")
    private static let UPI_ID = rx("UPI ?(?:Transaction ?ID|Txn ?ID|Ref)")
    private static let UPI_ID_VALUE = rx("UPI ?Transaction ?ID ?:? ?[0-9]{9,}")
    private static let STATEMENT_TITLE = rx("Transaction ?statement")
    private static let BANK = rx("(?:opening|closing) ?balance|withdrawal ?(?:amt|amount)|(?<![A-Za-z])IFSC|account ?statement|statement of account|^(?=.*(?<![A-Za-z])date)(?=.*(?<![A-Za-z])balance)")
    private static let AMOUNT_AND_BALANCE = rx(#"[0-9]\.[0-9]{2} ?(?:Dr|Cr)? [0-9,]*[0-9]\.[0-9]{2} ?(?:Dr|Cr)?$"#)

    /// The signature this reader has always accepted: a UPI Transaction ID and a dated line.
    static func hasSignature(_ lines: [String]) -> Bool { lines.contains { UPI_ID_VALUE.contains($0) } && lines.contains { DATE_RX.contains($0) } }

    // Google Pay never marks an amount Dr or Cr.
    private static let DR_CR = rx(#"[0-9]\.[0-9]{2} ?\(?(?:Dr|Cr)(?![a-z])"#)

    static func looksLikeBank(_ lines: [String]) -> Bool {
        lines.contains { BANK.contains($0) } || lines.filter { ANCHOR.contains($0) && AMOUNT_AND_BALANCE.contains($0) }.count >= 2
            || lines.filter { DR_CR.contains($0) }.count >= 2
    }

    /// Other signs of a Google Pay statement. Never true for something that looks like a bank statement.
    static func looksLikeStatement(_ lines: [String]) -> Bool {
        if looksLikeBank(lines) { return false }
        let layout = layout(lines)
        let rows = layout.blocks.filter { block in block.contains { startsWithPhrase(withoutDateTime($0)) } }.count
        if rows >= 3 { return true }
        if rows == 0 { return false }
        let t = totals(layout.header)
        return (t.sent != nil && t.received != nil)
            // The name counts in the title or the note only: a bank narration can wrap to "GOOGLE PAY/...".
            || layout.header.contains { MENTION.contains($0) && !ANCHOR.contains($0) }
            || lines.contains { NOTE.contains($0) && MENTION.contains($0) }
            || (lines.contains { STATEMENT_TITLE.contains($0) } && lines.contains { UPI_ID.contains($0) })
    }
}
