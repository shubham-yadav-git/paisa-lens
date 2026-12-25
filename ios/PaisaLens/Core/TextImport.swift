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
    private static let CLOSING = Rx(#"closing balance|closing bal\b|balance c/?f|carried forward"#, ignoreCase: true)

    static func parse(fileName: String, text: String, accountLast4: String? = nil, zone: TimeZone = .current) -> StatementImporter.Report {
        let lines = text.replacingOccurrences(of: "\r\n", with: "\n").replacingOccurrences(of: "\r", with: "\n")
            .split(separator: "\n").map { String($0).collapseSpaces() }.filter { !$0.isEmpty }
        if lines.contains(where: { GP_TXN_ID.contains($0) }) && lines.contains(where: { GP_DATE.contains($0) }) {
            let gp = parseGooglePay(fileName: fileName, lines: lines, accountLast4: accountLast4, zone: zone)
            if !gp.records.isEmpty { return gp }
        }
        if lines.contains(where: { PP_TYPE_AMOUNT.contains($0) || PP_AMOUNT_TYPE.contains($0) }) {
            let pp = parsePhonePe(fileName: fileName, lines: lines, accountLast4: accountLast4, zone: zone)
            if !pp.records.isEmpty { return pp }
        }

        // Join continuation lines (narrations wrap) onto the row that started with a date.
        var rows: [(StatementImporter.Day, String)] = []
        var opening: Int64? = nil
        var summaryOpening: Int64? = nil
        var closing: Int64? = nil
        var summaryClosing: Int64? = nil
        for (li, line) in lines.enumerated() {
            // "Closing Balance 12,345.00" (not a summary heading that also says Opening).
            if CLOSING.contains(line) && !OPENING.contains(line), LEAD_DATE.find(line) == nil,
               let b = MONEY.findAll(line).last, let v = StatementImporter.money(b.g(1)) {
                closing = abs(v)
                continue
            }
            if OPENING.contains(line) {
                if let b = MONEY.findAll(line).last, let v = StatementImporter.money(b.g(1)) {
                    if rows.isEmpty { if opening == nil { opening = abs(v) } } else if summaryOpening == nil { summaryOpening = abs(v) }
                    continue
                }
                // A summary heading ("Opening Balance  Dr Count  Cr Count …", HDFC) with its figures on
                // the next line: the first figure is the opening balance.
                if li + 1 < lines.count, LEAD_DATE.find(lines[li + 1]) == nil, let f = MONEY.findAll(lines[li + 1]).first,
                   let v = StatementImporter.money(f.g(1)), summaryOpening == nil {
                    summaryOpening = abs(v)
                    // "… Debits Credits Closing Bal": the last figure is the closing balance.
                    if CLOSING.contains(line), let l = MONEY.findAll(lines[li + 1]).last, let c = StatementImporter.money(l.g(1)) { summaryClosing = abs(c) }
                }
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
        var skippedLines: [String] = []
        func dayText(_ d: StatementImporter.Day) -> String { String(format: "%02d/%02d/%04d", d.day, d.month, d.year) }
        for (day, rest0) in rows {
            // Drop a value-date column right after the transaction date.
            var rest = rest0
            if let m = SECOND_DATE.find(rest) { rest = (rest as NSString).substring(from: m.range.length) }
            let amounts = MONEY.findAll(rest)
            guard let first = amounts.first else { skipped += 1; skippedLines.append("\(dayText(day)) \(rest0)"); continue }
            let desc = (rest as NSString).substring(to: first.range.location).trimmed
            var values = amounts.compactMap { m -> (Int64, String)? in StatementImporter.money(m.g(1)).map { ($0, m.g(2).lowercased()) } }
            // "0.00" in the empty withdrawal/deposit column (ICICI): not the amount.
            if values.count >= 3 { values = values.dropLast().filter { $0.0 != 0 } + [values[values.count - 1]] }
            guard !values.isEmpty else { skipped += 1; skippedLines.append("\(dayText(day)) \(rest0)"); continue }
            let amt = values.count >= 2 ? values[values.count - 2] : values[0]
            let balance: Int64? = values.count >= 2 ? abs(values[values.count - 1].0) : nil
            var direction: Direction? = nil
            if amt.1 == "dr" || amt.0 < 0 { direction = .DEBIT } else if amt.1 == "cr" { direction = .CREDIT }
            let amount = abs(amt.0)
            guard amount > 0 else { skipped += 1; skippedLines.append("\(dayText(day)) \(rest0)"); continue }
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
            guard let dir = c.direction ?? chosen[i] ?? ((!anyBalance && c.creditHint) ? .CREDIT : nil) else {
                skipped += 1; skippedLines.append("\(dayText(c.day)) \(c.rest)"); continue
            }
            let ts = c.day.timestamp(hour: StatementImporter.STATEMENT_HOUR, zone: zone)
            let rowText = "\(c.day.year)-\(c.day.month)-\(c.day.day) \(c.rest)"
            records.append(StatementImporter.record(fileName: fileName, desc: c.desc, amount: c.amount, direction: dir, ts: ts,
                                                    ref: nil, accountLast4: accountLast4, balance: c.balance, rowText: rowText))
        }
        let ends = Reconcile.balanceEnds(records)
        return StatementImporter.Report(records: records, skippedRows: skipped, headerFound: !rows.isEmpty,
                                        skippedLines: StatementImport.capped(skippedLines),
                                        openingPaise: opening ?? summaryOpening ?? ends?.opening,
                                        closingPaise: closing ?? summaryClosing ?? ends?.closing)
    }
}

// MARK: Google Pay statement PDFs (same rules and row text as Android)
//
// Per transaction: "01 Jun, 2026", "08:21 PM", "Paid to X" / "Received from X" / "Self transfer to <bank> 2459",
// "UPI Transaction ID: 615200307444", "Paid by <bank> 3531" (or "Paid to <bank> 2459" for money in), "₹11,000".
// Lines may arrive in that order or regrouped by position ("01 Jun, 2026 Paid to X ₹11,000").
extension PdfStatementParser {
    static let GP_DATE = Rx(#"\b(\d{1,2}) ([A-Z][a-z]{2}),? (\d{4})\b"#)
    static let GP_TIME = Rx(#"\b(\d{1,2}):(\d{2})\s*([AaPp][Mm])\b"#)
    static let GP_TXN_ID = Rx(#"UPI Transaction ID\s*:?\s*(\d{9,})"#, ignoreCase: true)
    static let GP_AMOUNT = Rx(#"(?:₹|Rs\.?|INR)\s*((?:\d{1,3}(?:,\d{2,3})+|\d+)(?:\.\s?\d{1,2})?)"#)
    static let GP_KIND = Rx(#"\b(Paid to|Received from|Self transfer to)\s+(.+?)(?=\s{2,}|\s+UPI Transaction ID|\s+(?:Paid by|Paid to)\s|\s+(?:₹|Rs)|\s+\d{1,2}:\d{2}\s*[AP]M|$)"#, ignoreCase: true)
    static let GP_OWN = Rx(#"\b(Paid by|Paid to)\s+((?:(?!Paid |Received |UPI |₹).)+?)\s+(\d{4})\b(?!\d)"#)
    static let GP_TRAILING_DIGITS = Rx(#"\s+(\d{4})$"#)
    static let GP_NOISE = Rx(#"^(Transaction statement|Date & time|Page \d+ of \d+|Note:|received\. Any payments|Sent$|Received$)"#)

    static func parseGooglePay(fileName: String, lines: [String], accountLast4: String?, zone: TimeZone) -> StatementImporter.Report {
        let start = (lines.firstIndex { $0.hasPrefix("Date & time") }).map { $0 + 1 } ?? 0
        var blocks: [[String]] = []
        for line in lines[start...] {
            if GP_NOISE.contains(line) { continue }
            if let dm = GP_DATE.find(line), dm.range.location == 0 { blocks.append([line]) }
            else if !blocks.isEmpty { blocks[blocks.count - 1].append(line) }
        }
        var records: [ParsedRecord] = []
        var skipped = 0
        var skippedLines: [String] = []
        for block in blocks {
            let text = block.joined(separator: "  ")
            guard let dm = GP_DATE.find(text),
                  let day = StatementImporter.parseDate("\(dm.g(1)) \(dm.g(2)) \(dm.g(3))"),
                  let kind = GP_KIND.find(text),
                  let am = GP_AMOUNT.find(text),
                  let amount = Amounts.toPaise(am.g(1).replacingOccurrences(of: " ", with: "")), amount > 0
            else { skipped += 1; skippedLines.append(text); continue }
            let k = kind.g(1).lowercased()
            let party = kind.g(2).trimmed
            let selfTransfer = k.hasPrefix("self")
            let direction: Direction = k.hasPrefix("received") ? .CREDIT : .DEBIT
            // The user's own account: "Paid by <bank> 3531" (out) or "Paid to <bank> 2459" (in), never the payee's "Paid to X".
            let own = GP_OWN.findAll(text).first { $0.range.location != kind.range.location }
            let acct = own?.g(3) ?? accountLast4
            let bank = own.map { $0.g(2).trimmed }
            var hour = StatementImporter.STATEMENT_HOUR, minute = 0
            if let tm = GP_TIME.find(text), let h = Int(tm.g(1)), let mi = Int(tm.g(2)), (1...12).contains(h), (0...59).contains(mi) {
                let ap = tm.g(3).lowercased()
                hour = ap == "pm" && h < 12 ? h + 12 : (ap == "am" && h == 12 ? 0 : h)
                minute = mi
            }
            let ref = GP_TXN_ID.find(text)?.g(1)
            // Self transfers name the destination account; "XX2459" lets the account rules link it as your own transfer.
            let target = selfTransfer ? GP_TRAILING_DIGITS.find(party)?.g(1) : nil
            let desc: String
            if selfTransfer { desc = "Self transfer to \(GP_TRAILING_DIGITS.replace(party, with: "")) XX\(target ?? "")".trimmed }
            else if direction == .CREDIT { desc = "Received from \(party)" }
            else { desc = "Paid to \(party)" }
            var cal = Calendar(identifier: .gregorian); cal.timeZone = zone
            let date = cal.date(from: DateComponents(year: day.year, month: day.month, day: day.day, hour: hour, minute: minute))!
            let ts = Clock.ms(date)
            let iso = String(format: "%04d-%02d-%02d", day.year, day.month, day.day)
            let rowText = ["gpay", ref, "\(iso) \(String(format: "%02d:%02d", hour, minute))", desc,
                           bank.map { "\(direction == .CREDIT ? "to" : "by") \($0) XX\(acct ?? "")" },
                           "\(amount / 100).\(String(format: "%02d", amount % 100))"].compactMap { $0 }.joined(separator: " ")
            var r = StatementImporter.record(fileName: fileName, desc: desc, amount: amount, direction: direction, ts: ts,
                                             ref: ref, accountLast4: acct, balance: nil, rowText: rowText)
            r.channel = .UPI
            r.counterparty = selfTransfer ? desc : String(party.prefix(40))
            records.append(r)
        }
        return StatementImporter.Report(records: records, skippedRows: skipped, headerFound: !blocks.isEmpty,
                                        skippedLines: StatementImport.capped(skippedLines))
    }
}

// MARK: PhonePe statement PDFs (same layout and row text as Android, so both apps hash rows alike)
//
// Each transaction starts with "Dec 24, 2026", has a time, "Paid to X" / "Received from X", an
// explicit DEBIT / CREDIT with a ₹ amount, then Transaction ID, UTR No. and "Paid by XX1234".
extension PdfStatementParser {
    // The ₹ glyph sometimes extracts as nothing or as a stray character, so the currency token is optional.
    static let PP_MONEY = #"(?:₹|Rs\.?|INR|[^\s\d])?\s*((?:\d{1,3}(?:,\d{2,3})+|\d+)(?:\.\d{1,2})?)"#
    static let PP_TYPE_AMOUNT = Rx(#"\b(DEBIT|CREDIT)\s*"# + PP_MONEY)
    static let PP_AMOUNT_TYPE = Rx(#"(?:₹|Rs\.?|INR)\s*((?:\d{1,3}(?:,\d{2,3})+|\d+)(?:\.\d{1,2})?)\s+(DEBIT|CREDIT)\b"#)
    static let PP_DATE = Rx(#"^([A-Z][a-z]{2}) (\d{1,2}),? (\d{4})\b"#)
    static let PP_TIME = Rx(#"\b(\d{1,2}):(\d{2})\s*([AaPp][Mm])\b"#)
    static let PP_TXN_ID = Rx(#"Transaction ID\s*:?\s*([A-Za-z0-9]{6,})"#, ignoreCase: true)
    static let PP_UTR = Rx(#"UTR\s*(?:No\.?|Number)?\s*:?\s*(\d{9,})"#, ignoreCase: true)
    static let PP_ACCOUNT = Rx(#"\b(?:Paid by|Debited from|Credited to)\s*:?\s*[Xx*]*(\d{4})\b"#)
    static let PP_PARTY = Rx(#"^(?:Paid to|Received from|Sent to|Payment to|Refund from|Transfer to|Transfer from)\s+(.+)$"#, ignoreCase: true)

    static func parsePhonePe(fileName: String, lines: [String], accountLast4: String?, zone: TimeZone) -> StatementImporter.Report {
        var blocks: [[String]] = []
        for line in lines {
            if PP_DATE.contains(line) { blocks.append([line]) } else if !blocks.isEmpty { blocks[blocks.count - 1].append(line) }
        }
        var records: [ParsedRecord] = []
        var skipped = 0
        for block in blocks {
            let text = block.joined(separator: " ")
            let ns = text as NSString
            guard let dm = PP_DATE.find(text),
                  let day = StatementImporter.parseDate("\(dm.g(1)) \(dm.g(2)), \(dm.g(3))") else { skipped += 1; continue }
            let ta = PP_TYPE_AMOUNT.find(text)
            let at = ta == nil ? PP_AMOUNT_TYPE.find(text) : nil
            guard let money = ta ?? at else { skipped += 1; continue }
            let type = ta?.g(1) ?? at!.g(2)
            guard let amount = Amounts.toPaise(ta?.g(2) ?? at!.g(1)), amount > 0 else { skipped += 1; continue }
            let direction: Direction = type == "DEBIT" ? .DEBIT : .CREDIT

            let time = PP_TIME.find(text)
            var hour = StatementImporter.STATEMENT_HOUR, minute = 0
            if let tm = time, let h = Int(tm.g(1)), let mi = Int(tm.g(2)), (1...12).contains(h), (0...59).contains(mi) {
                let ap = tm.g(3).lowercased()
                hour = ap == "pm" && h < 12 ? h + 12 : (ap == "am" && h == 12 ? 0 : h)
                minute = mi
            }
            let descStart = dm.range.location + dm.range.length
            var desc = ns.substring(with: NSRange(location: descStart, length: max(0, money.range.location - descStart)))
            if let tm = time { desc = desc.replacingOccurrences(of: ns.substring(with: tm.range), with: " ") }
            desc = desc.collapseSpaces().trimmed
            let txnId = PP_TXN_ID.find(text)?.g(1)
            let utr = PP_UTR.find(text)?.g(1)
            // One PhonePe statement can cover several bank accounts: the one printed on the row wins.
            let acct = PP_ACCOUNT.find(text)?.g(1) ?? accountLast4
            let party = PP_PARTY.find(desc).map { String($0.g(1).trimmed.prefix(40)) } ?? (desc.isEmpty ? nil : String(desc.prefix(40)))

            var cal = Calendar(identifier: .gregorian); cal.timeZone = zone
            let date = cal.date(from: DateComponents(year: day.year, month: day.month, day: day.day, hour: hour, minute: minute))!
            let ts = Clock.ms(date)
            let iso = String(format: "%04d-%02d-%02d", day.year, day.month, day.day)
            let rowText = ["phonepe", txnId, "\(iso) \(String(format: "%02d:%02d", hour, minute))", desc, type,
                           "\(amount / 100).\(String(format: "%02d", amount % 100))", utr].compactMap { $0 }.joined(separator: " ")
            var r = StatementImporter.record(fileName: fileName, desc: desc, amount: amount, direction: direction, ts: ts,
                                             ref: utr, accountLast4: acct, balance: nil, rowText: rowText)
            r.channel = .UPI
            r.counterparty = party
            records.append(r)
        }
        return StatementImporter.Report(records: records, skippedRows: skipped, headerFound: !blocks.isEmpty)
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
