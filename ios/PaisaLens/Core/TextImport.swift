import Foundation

/// Statement text extracted from a PDF (PDFKit gives lines, not columns), turned into records.
///
/// A row is a line (or a line plus its continuation lines) that starts with a date. The amounts at the
/// end of the row are read right to left: the last one is the running balance when the statement has
/// one. Direction comes from an explicit Dr/Cr marker, else from how the balance changed. If neither
/// is available the row is skipped and counted, never guessed.
enum PdfStatementParser {

    // An optional serial-number / transaction-id column ("1  01/12/2026 …" ICICI, "S83145670 01/12/2026" PNB) before the date.
    private static let LEAD_DATE = Rx(#"^\s*(?:[A-Za-z]{0,3}\d{1,10}[.)]?\s+)?(\d{1,2}[/\-.]\d{1,2}[/\-.]\d{2,4}|\d{4}-\d{1,2}-\d{1,2}|\d{1,2}[ \-/][A-Za-z]{3}[ \-/]\d{2,4}|[A-Za-z]{3} \d{1,2}, \d{4})\b"#)
    private static let MONEY = Rx(#"(?<![\w/.\-])(-?(?:\d{1,3}(?:,\d{2,3})+|\d+)\.\d{2})(?:\s*\(?(Dr|Cr|DR|CR|dr|cr)\)?)?(?![\w/])"#)
    private static let SECOND_DATE = Rx(#"^\s*(\d{1,2}[/\-.]\d{1,2}[/\-.]\d{2,4}|\d{1,2}[ \-/][A-Za-z]{3}[ \-/]\d{2,4})\s+"#)
    private static let CREDIT_HINT = Rx(#"\b(neft cr|imps cr|by transfer|by clg|salary|refund|reversal|interest|cashback|deposit|credited|received)\b|^(?:upi[-/])?cr[-/]"#, ignoreCase: true)
    private static let OPENING = Rx(#"opening balance|balance b/?f|brought forward"#, ignoreCase: true)

    static func parse(fileName: String, text: String, accountLast4: String? = nil, zone: TimeZone = .current) -> StatementImporter.Report {
        let lines = text.replacingOccurrences(of: "\r\n", with: "\n").replacingOccurrences(of: "\r", with: "\n")
            .split(separator: "\n").map { String($0).collapseSpaces() }.filter { !$0.isEmpty }

        // Join continuation lines (narrations wrap) onto the row that started with a date.
        var rows: [(StatementImporter.Day, String)] = []
        var opening: Int64? = nil
        var summaryOpening: Int64? = nil
        for (li, line) in lines.enumerated() {
            if OPENING.contains(line) {
                if let b = MONEY.findAll(line).last, let v = StatementImporter.money(b.g(1)) {
                    if rows.isEmpty { if opening == nil { opening = abs(v) } } else if summaryOpening == nil { summaryOpening = abs(v) }
                    continue
                }
                // A summary heading ("Opening Balance  Dr Count  Cr Count …", HDFC) with its figures on
                // the next line: the first figure is the opening balance.
                if li + 1 < lines.count, LEAD_DATE.find(lines[li + 1]) == nil, let f = MONEY.findAll(lines[li + 1]).first,
                   let v = StatementImporter.money(f.g(1)), summaryOpening == nil { summaryOpening = abs(v) }
            }
            if let m = LEAD_DATE.find(line), let day = StatementImporter.parseDate(m.g(1)) {
                rows.append((day, String((line as NSString).substring(from: m.range.location + m.range.length)).trimmed))
            } else if !rows.isEmpty && MONEY.findAll(rows[rows.count - 1].1).isEmpty {
                rows[rows.count - 1].1 += " " + line
            }
        }

        // Pass 1: amounts, balance and any explicit direction for each row.
        struct Cand { let day: StatementImporter.Day; let rest: String; let desc: String; let amount: Int64; let balance: Int64?
                      let direction: Direction?; let creditHint: Bool }
        var cands: [Cand] = []
        var skipped = 0
        for (day, rest0) in rows {
            // Drop a value-date column right after the transaction date.
            var rest = rest0
            if let m = SECOND_DATE.find(rest) { rest = (rest as NSString).substring(from: m.range.length) }
            let amounts = MONEY.findAll(rest)
            guard let first = amounts.first else { skipped += 1; continue }
            let desc = (rest as NSString).substring(to: first.range.location).trimmed
            var values = amounts.compactMap { m -> (Int64, String)? in StatementImporter.money(m.g(1)).map { ($0, m.g(2).lowercased()) } }
            // "0.00" in the empty withdrawal/deposit column (ICICI): not the amount.
            if values.count >= 3 { values = values.dropLast().filter { $0.0 != 0 } + [values[values.count - 1]] }
            guard !values.isEmpty else { skipped += 1; continue }
            let amt = values.count >= 2 ? values[values.count - 2] : values[0]
            let balance: Int64? = values.count >= 2 ? abs(values[values.count - 1].0) : nil
            var direction: Direction? = nil
            if amt.1 == "dr" || amt.0 < 0 { direction = .DEBIT } else if amt.1 == "cr" { direction = .CREDIT }
            let amount = abs(amt.0)
            guard amount > 0 else { skipped += 1; continue }
            cands.append(Cand(day: day, rest: rest, desc: desc, amount: amount, balance: balance, direction: direction, creditHint: CREDIT_HINT.contains(desc)))
        }

        // Pass 2: direction from the running balance. Statements are printed oldest-first or
        // newest-first; use whichever order makes more balances add up.
        func fromBalance(_ prev: Int64?, _ c: Cand) -> Direction? {
            guard let b = c.balance, let p = prev else { return nil }
            if b == p - c.amount { return .DEBIT }
            if b == p + c.amount { return .CREDIT }
            return nil
        }
        let n = cands.count
        let start = opening ?? summaryOpening
        let forward = (0..<n).map { i in fromBalance(i == 0 ? start : cands[i - 1].balance, cands[i]) }
        let backward = (0..<n).map { i in fromBalance(i == n - 1 ? nil : cands[i + 1].balance, cands[i]) }
        let chosen = backward.compactMap { $0 }.count > forward.compactMap { $0 }.count ? backward : forward
        let anyBalance = cands.contains { $0.balance != nil }

        var records: [ParsedRecord] = []
        for (i, c) in cands.enumerated() {
            guard let dir = c.direction ?? chosen[i] ?? ((!anyBalance && c.creditHint) ? .CREDIT : nil) else { skipped += 1; continue }
            let ts = c.day.timestamp(hour: StatementImporter.STATEMENT_HOUR, zone: zone)
            let rowText = "\(c.day.year)-\(c.day.month)-\(c.day.day) \(c.rest)"
            records.append(StatementImporter.record(fileName: fileName, desc: c.desc, amount: c.amount, direction: dir, ts: ts,
                                                    ref: nil, accountLast4: accountLast4, balance: c.balance, rowText: rowText))
        }
        return StatementImporter.Report(records: records, skippedRows: skipped, headerFound: !rows.isEmpty)
    }
}

/// Splitting and dating text the user pastes (one or many bank SMS copied from Messages).
enum MessageText {

    /// Blocks separated by blank lines are separate messages. A block whose every line is itself a
    /// complete alert (amount plus a debit/credit word) is split per line.
    static func split(_ text: String) -> [String] {
        let norm = text.replacingOccurrences(of: "\r\n", with: "\n").replacingOccurrences(of: "\r", with: "\n")
        var blocks: [String] = []
        var cur: [String] = []
        for line in norm.split(separator: "\n", omittingEmptySubsequences: false).map(String.init) {
            if line.trimmed.isEmpty { if !cur.isEmpty { blocks.append(cur.joined(separator: "\n")); cur = [] } }
            else { cur.append(line) }
        }
        if !cur.isEmpty { blocks.append(cur.joined(separator: "\n")) }
        var out: [String] = []
        for b in blocks {
            let lines = b.split(separator: "\n").map { String($0).trimmed }.filter { !$0.isEmpty }
            if lines.count > 1 && lines.allSatisfy(looksComplete) { out += lines } else { out.append(b.collapseSpaces()) }
        }
        return out
    }

    private static let MOVE = Rx(#"\b(debited|credited|spent|sent|paid|withdrawn|received|refund(?:ed)?|reversed)\b"#, ignoreCase: true)
    private static func looksComplete(_ line: String) -> Bool {
        Amounts.firstAmount(line) != nil && MOVE.contains(line)
    }

    private static let DATES: [Rx] = [
        Rx(#"\b(\d{4}-\d{2}-\d{2})\b"#),
        Rx(#"\b(\d{1,2}[/\-]\d{1,2}[/\-](?:\d{4}|\d{2}))\b"#),
        Rx(#"\b(\d{1,2}[\- ]?[A-Za-z]{3}[\- ]?(?:\d{4}|\d{2}))\b"#),
    ]
    private static let TIME = Rx(#"\b(\d{1,2}):(\d{2})(?::\d{2})?\s*([AaPp][Mm])?\b"#)

    /// The date written in an SMS body ("On 24/12/26", "24Dec26", "2026-12-24:10:15:00"), at noon local
    /// time, or nil. Dates in the future are rejected (they are usually due dates).
    static func date(in text: String, zone: TimeZone = .current, now: Int64 = Clock.nowMs()) -> (ts: Int64, timeKnown: Bool)? {
        for rx in DATES {
            for m in rx.findAll(text) {
                var s = m.g(1)
                // "24Dec26" -> "24 Dec 26"
                if let c = Rx(#"^(\d{1,2})[\- ]?([A-Za-z]{3})[\- ]?(\d{2,4})$"#).find(s) { s = "\(c.g(1)) \(c.g(2)) \(c.g(3))" }
                guard let day = StatementImporter.parseDate(s) else { continue }
                var hour = StatementImporter.STATEMENT_HOUR, minute = 0, known = false
                let after = (text as NSString).substring(from: m.range.location + m.range.length)
                if let t = TIME.find(String(after.prefix(14))), var h = Int(t.g(1)), let mi = Int(t.g(2)), h < 24, mi < 60 {
                    let ap = t.g(3).lowercased()
                    if ap == "pm" && h < 12 { h += 12 }; if ap == "am" && h == 12 { h = 0 }
                    hour = h; minute = mi; known = true
                }
                var cal = Calendar(identifier: .gregorian); cal.timeZone = zone
                guard let d = cal.date(from: DateComponents(year: day.year, month: day.month, day: day.day, hour: hour, minute: minute)) else { continue }
                let ts = Clock.ms(d)
                if ts > now + 86_400_000 { continue }
                return (ts, known)
            }
        }
        return nil
    }
}
