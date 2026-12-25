import Foundation

/// Imports bank / UPI-app statements exported as CSV (or XLS saved as CSV). Port of StatementImporter.kt.
/// The header row and columns are detected by name, so most Indian bank and PhonePe / GPay / Paytm
/// exports work without configuration.
enum StatementImporter {

    struct Report {
        var records: [ParsedRecord]; var skippedRows: Int; var headerFound: Bool
        /// Raw text of the skipped rows (reconciliation shows them with "Add manually").
        var skippedLines: [String] = []
        /// Opening / closing balance: printed on the statement, else from the first / last running balance.
        var openingPaise: Int64? = nil
        var closingPaise: Int64? = nil
        // Filled by the PDF readers.
        var reader: String = ""
        /// Payments marked failed, pending and the like: they moved no money.
        var skippedStatus: Int = 0
        var statusLines: [String] = []
        var skipReasons: [String: Int] = [:]
        var notEnglish: Bool = false
        /// The totals printed on a Google Pay statement, and what the rows read add up to on the same
        /// basis (no self transfers).
        var expectedSentPaise: Int64? = nil
        var expectedReceivedPaise: Int64? = nil
        var readSentPaise: Int64 = 0
        var readReceivedPaise: Int64 = 0

        var sumMismatch: Bool {
            (expectedSentPaise != nil && expectedSentPaise != readSentPaise)
                || (expectedReceivedPaise != nil && expectedReceivedPaise != readReceivedPaise)
        }
    }

    /// Statement rows have no reliable time of day; we place them at noon local time.
    static let STATEMENT_HOUR = 12

    static let DATE_COLS = ["transaction date", "txn date", "tran date", "date", "value date", "posting date"]
    static let DESC_COLS = ["narration", "description", "particulars", "transaction details", "details", "remarks", "transaction remarks"]
    static let DEBIT_COLS = ["withdrawal amt", "withdrawal amount", "withdrawal", "debit amount", "debit", "dr amount", "dr"]
    static let CREDIT_COLS = ["deposit amt", "deposit amount", "deposit", "credit amount", "credit", "cr amount", "cr"]
    static let AMOUNT_COLS = ["amount", "transaction amount", "amount (inr)", "amount(inr)"]
    static let TYPE_COLS = ["type", "dr/cr", "cr/dr", "transaction type", "debit/credit"]
    static let REF_COLS = ["upi ref no", "utr", "utr no", "reference no", "ref no", "chq/ref no", "chq./ref.no.", "reference", "transaction id", "ref"]
    static let BAL_COLS = ["closing balance", "balance", "running balance", "available balance"]

    /// Columns naming the account a row's money left or arrived in (PhonePe: "XXXXXXXX3531").
    static let ACCOUNT_COLS = ["account", "account no", "paid by", "debited from", "credited to"]
    private static let MASKED_CELL = Rx(#"^[Xx*•]{2,}\d{3,6}$"#)
    /// "XXXXXXXX3531", "Kotak Bank XX3531" or a full account number; never a UPI ID.
    private static let ACCOUNT_CELL = Rx(#"^[^@]*?(\d{3,})$"#)

    static func `import`(fileName: String, content: String, accountLast4: String? = nil, zone: TimeZone = .current) -> Report {
        let rows = parseCsv(content)
        let amountish = (DEBIT_COLS + CREDIT_COLS + AMOUNT_COLS).map(norm)
        let dateish = DATE_COLS.map(norm)
        guard let headerIdx = rows.firstIndex(where: { row in
            let cells = row.map(norm)
            return cells.contains(where: { dateish.contains($0) }) && cells.contains(where: { amountish.contains($0) })
        }) else { return Report(records: [], skippedRows: rows.count, headerFound: false) }
        let header = rows[headerIdx].map(norm)
        func col(_ names: [String]) -> Int {
            for n in names { if let i = header.firstIndex(of: norm(n)) { return i } }
            return -1
        }
        let cDate = col(DATE_COLS), cDesc = col(DESC_COLS), cDebit = col(DEBIT_COLS)
        let cCredit = col(CREDIT_COLS), cAmount = col(AMOUNT_COLS), cType = col(TYPE_COLS)
        let cRef = col(REF_COLS), cBal = col(BAL_COLS)
        // Named account columns, else any column that is mostly masked account numbers.
        var accountCols = ACCOUNT_COLS.compactMap { n in header.firstIndex(of: n).map { (col: $0, name: n) } }
        if accountCols.isEmpty {
            let data = rows.dropFirst(headerIdx + 1).filter { cDate < $0.count && parseDate($0[cDate].trimmed) != nil }
            let used: Set<Int> = [cDate, cDesc, cDebit, cCredit, cAmount, cType, cRef, cBal]
            if let i = header.indices.first(where: { i in
                if used.contains(i) { return false }
                let cells = data.compactMap { i < $0.count ? $0[i].trimmed : nil }.filter { !$0.isEmpty }
                return !cells.isEmpty && cells.filter { MASKED_CELL.contains($0) }.count * 2 > cells.count
            }) { accountCols = [(i, "account")] }
        }

        var out: [ParsedRecord] = []
        var skipped = 0
        var skippedLines: [String] = []
        for row in rows.dropFirst(headerIdx + 1) {
            func cell(_ i: Int) -> String { i >= 0 && i < row.count ? row[i].trimmed : "" }
            // A row with a date that couldn't be read is worth showing; blank / footer lines aren't.
            func skip() { skipped += 1; if parseDate(cell(cDate)) != nil { skippedLines.append(row.joined(separator: ",")) } }
            guard let day = parseDate(cell(cDate)) else { skipped += 1; continue }
            let desc = cell(cDesc)
            let debit = money(cell(cDebit)), credit = money(cell(cCredit))
            let amount: Int64, direction: Direction
            if let d = debit, d > 0 { amount = d; direction = .DEBIT }
            else if let c = credit, c > 0 { amount = c; direction = .CREDIT }
            else if cAmount >= 0 {
                let raw = cell(cAmount)
                let t = cell(cType).lowercased()
                guard let a = money(raw), a != 0 else { skip(); continue }
                if t.hasPrefix("d") || raw.trimmed.hasPrefix("-") || raw.lowercased().hasSuffix("dr") { amount = abs(a); direction = .DEBIT }
                else if t.hasPrefix("c") || raw.lowercased().hasSuffix("cr") { amount = abs(a); direction = .CREDIT }
                else { skip(); continue }
            } else { skip(); continue }

            let ts = day.timestamp(hour: STATEMENT_HOUR, zone: zone)
            let refCell: String? = {
                let r = cell(cRef)
                return (r.count >= 9 && r.contains(where: { $0.isNumber }) && !r.allSatisfy({ $0 == "0" })) ? r : nil
            }()
            let rowText = row.joined(separator: ",")
            // The row's own account wins over the one picked for the whole statement. On money out,
            // "credited to" is the payee's account; on money in, "paid by" is the payer's.
            let others = direction == .DEBIT ? ["credited to"] : ["paid by", "debited from"]
            let rowAccount = accountCols.lazy.filter { !others.contains($0.name) }
                .compactMap { ACCOUNT_CELL.find(cell($0.col)).map { String($0.g(1).suffix(4)) } }.first
            out.append(record(fileName: fileName, desc: desc, amount: amount, direction: direction, ts: ts,
                              ref: refCell, accountLast4: rowAccount ?? accountLast4, balance: money(cell(cBal)).map { abs($0) }, rowText: rowText))
        }
        let ends = Reconcile.balanceEnds(out)
        return Report(records: out, skippedRows: skipped, headerFound: true, skippedLines: StatementImport.capped(skippedLines),
                      openingPaise: ends?.opening, closingPaise: ends?.closing)
    }

    private static let REV = Rx(#"\brev(?:ersal|ersed)?\b"#)
    private static let ATM = Rx(#"\batm\b|cash wdl|nwd|cash withdrawal"#)
    private static let BILL = Rx(#"\bcred\b|cc ?payment|credit card|card ?bill"#)
    private static let CARDISH = Rx(#"\b(pos|card|ecom)\b"#)
    private static let NETB = Rx(#"\b(neft|imps|rtgs)\b"#)
    private static let REF12 = Rx(#"\b(\d{12})\b"#)

    /// Shared by CSV and PDF import so both classify rows the same way.
    static func record(fileName: String, desc: String, amount: Int64, direction: Direction, ts: Int64, ref refCell: String?,
                       accountLast4: String?, balance: Int64?, rowText: String) -> ParsedRecord {
        let lower = desc.lowercased()
        let kind: Kind
        if REV.contains(lower) { kind = .REVERSAL }
        else if lower.contains("refund") { kind = .REFUND }
        else if lower.contains("cashback") && direction == .CREDIT { kind = .CASHBACK }
        else if ATM.contains(lower) { kind = .CASH_WITHDRAWAL }
        else if BILL.contains(lower) && direction == .DEBIT { kind = .BILL_PAYMENT }
        else { kind = .PAYMENT }
        let channel: Channel
        if lower.contains("upi") { channel = .UPI }
        else if CARDISH.contains(lower) { channel = .CARD }
        else if kind == .CASH_WITHDRAWAL { channel = .ATM }
        else if NETB.contains(lower) { channel = .NETBANKING }
        else { channel = .OTHER }
        return ParsedRecord(
            source: .STATEMENT, sender: fileName, timestamp: ts, amountPaise: amount, direction: direction,
            kind: kind, channel: channel,
            ref: (refCell ?? REF12.find(desc)?.g(1))?.uppercased(),
            accountLast4: accountLast4,
            counterparty: narrationCounterparty(desc),
            balancePaise: balance,
            // Identified by content, not file name, so re-importing an overlapping statement never adds rows twice.
            rawHash: rawHashOf(.STATEMENT, accountLast4 ?? "", ts, rowText.lowercased()),
            raw: rowText,
            timeKnown: false
        )
    }

    private static let N_UPI = Rx(#"^UPI[-/](?:P2[AM][-/])?(?:DR[-/]|CR[-/])?(?:\d{9,}[-/])?([^-/]+)"#, ignoreCase: true)
    private static let N_POS = Rx(#"^(?:POS|ECOM|NEFT|IMPS|RTGS)[\s\-/:]+(?:[A-Z0-9]*\d[A-Z0-9]*[\s\-/:]+)?([A-Za-z][A-Za-z0-9 &.]+)"#, ignoreCase: true)
    private static let N_TO = Rx(#"(?:paid to|sent to|received from|to|from)\s+(.+)$"#, ignoreCase: true)

    /// "UPI-SWIGGY-swiggy@icici-ICIC0001-436512345678-Payment" -> "SWIGGY".
    static func narrationCounterparty(_ desc: String) -> String? {
        let d = desc.trimmed
        if d.isEmpty { return nil }
        if let m = N_UPI.find(d) {
            let v = m.g(1).trimmed
            if !v.isEmpty && !v.allSatisfy({ $0.isNumber }) { return String(v.prefix(40)) }
        }
        if let m = N_POS.find(d) { return String(m.g(1).trimmed.prefix(40)) }
        if let m = N_TO.find(d) { return String(m.g(1).trimmed.prefix(40)) }
        return String(d.prefix(40))
    }

    /// "Withdrawal Amt." -> "withdrawal amt". Column names go through the same function.
    static func norm(_ s: String) -> String {
        s.trimmed.trimChars("\"").lowercased().replacingOccurrences(of: ".", with: "").collapseSpaces()
    }

    private static let MONEY_WORDS = Rx(#"(?i)\b(rs\.?|inr|dr|cr)\b"#)

    static func money(_ s: String) -> Int64? {
        let t = MONEY_WORDS.replace(s.trimmed.replacingOccurrences(of: "₹", with: ""), with: "")
            .replacingOccurrences(of: ",", with: "").trimmed
        if t.isEmpty || t == "-" { return nil }
        let neg = t.hasPrefix("-") || (t.hasPrefix("(") && t.hasSuffix(")"))
        let n = t.trimChars("-() ")
        guard let p = Amounts.toPaise(n) else { return nil }
        return neg ? -p : p
    }

    // MARK: dates

    /// A calendar day (no time zone yet).
    struct Day: Equatable {
        let year: Int, month: Int, day: Int
        func timestamp(hour: Int, zone: TimeZone) -> Int64 {
            var cal = Calendar(identifier: .gregorian); cal.timeZone = zone
            let d = cal.date(from: DateComponents(year: year, month: month, day: day, hour: hour))!
            return Clock.ms(d)
        }
    }

    private static let MONTHS = ["jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec"]
    private static let D = #"(\d{1,2})"#
    private static let MON = #"([A-Za-z]{3})"#
    private enum Order { case dmy, ymd, mdy }
    /// Formats from the Kotlin list. Parsed with regex rather than DateFormatter: DateFormatter's
    /// "yyyy" happily reads "26" as the year 26 AD.
    private static let FORMATS: [(Rx, Order)] = [
        (Rx("^" + D + #"/(\d{1,2})/(\d{4}|\d{2})$"#), .dmy),          // dd/MM/yyyy, dd/MM/yy
        (Rx("^" + D + #"-(\d{1,2})-(\d{4}|\d{2})$"#), .dmy),          // dd-MM-yyyy, dd-MM-yy
        (Rx(#"^(\d{4})-(\d{1,2})-(\d{1,2})$"#), .ymd),                // yyyy-MM-dd
        (Rx("^" + D + #"\.(\d{1,2})\.(\d{4})$"#), .dmy),              // dd.MM.yyyy
        (Rx("^" + D + "[ /-]" + MON + #"[ /-](\d{4}|\d{2})$"#), .dmy), // dd MMM yyyy, dd-MMM-yy, dd/MMM/yyyy, d MMM yyyy
        (Rx("^" + MON + " " + D + #", (\d{4})$"#), .mdy),             // MMM dd, yyyy
    ]
    private static let TRAILING_TIME = Rx(#"[ T]+\d{1,2}:\d{2}(?::\d{2})?\s*(?:[AaPp][Mm])?$"#)

    static func parseDate(_ s: String) -> Day? {
        let t = s.trimmed.trimChars("\"")
        if t.isEmpty { return nil }
        let datePart = TRAILING_TIME.replace(t, with: "").trimmed
        for (rx, order) in FORMATS {
            guard let m = rx.find(datePart) else { continue }
            let a = m.g(1), b = m.g(2), c = m.g(3)
            let (ys, ms, ds): (String, String, String)
            switch order {
            case .dmy: (ys, ms, ds) = (c, b, a)
            case .ymd: (ys, ms, ds) = (a, b, c)
            case .mdy: (ys, ms, ds) = (c, a, b)
            }
            guard var year = Int(ys), let day = Int(ds) else { continue }
            if ys.count == 2 { year += 2000 } // java.time "yy" = 2000-2099
            let month: Int
            if let n = Int(ms) { month = n }
            else if let i = MONTHS.firstIndex(of: ms.lowercased()) { month = i + 1 }
            else { continue }
            if valid(year, month, day) { return Day(year: year, month: month, day: day) }
        }
        return nil
    }

    static func valid(_ y: Int, _ m: Int, _ d: Int) -> Bool {
        guard (1...12).contains(m), d >= 1 else { return false }
        var cal = Calendar(identifier: .gregorian); cal.timeZone = TimeZone(identifier: "UTC")!
        guard let date = cal.date(from: DateComponents(year: y, month: m, day: 1)),
              let r = cal.range(of: .day, in: .month, for: date) else { return false }
        return r.contains(d)
    }

    // MARK: CSV

    /// RFC-4180-ish CSV: quotes, escaped quotes, CRLF, and tab- or semicolon-separated files.
    static func parseCsv(_ content: String) -> [[String]] {
        var text = content
        if text.hasPrefix("\u{FEFF}") { text.removeFirst() }
        // Swift treats "\r\n" as one Character, so normalise line endings before scanning.
        text = text.replacingOccurrences(of: "\r\n", with: "\n").replacingOccurrences(of: "\r", with: "\n")
        if text.trimmed.isEmpty { return [] }
        // Banks put a few title lines above the header, so look at the first 20 lines.
        let head = text.split(separator: "\n", omittingEmptySubsequences: false).prefix(20)
        let seps: [Character] = [",", "\t", ";"]
        var sep: Character = ","
        var best = -1
        for s in seps {
            let n = head.reduce(0) { $0 + $1.filter { $0 == s }.count }
            if n > best { best = n; sep = s }
        }
        var rows: [[String]] = []
        var row: [String] = []
        var cell = ""
        var inQuotes = false
        let chars = Array(text)
        var i = 0
        while i < chars.count {
            let ch = chars[i]
            if inQuotes {
                if ch == "\"" {
                    if i + 1 < chars.count && chars[i + 1] == "\"" { cell.append("\""); i += 1 } else { inQuotes = false }
                } else { cell.append(ch) }
            } else if ch == "\"" { inQuotes = true }
            else if ch == sep { row.append(cell); cell = "" }
            else if ch == "\n" {
                row.append(cell); cell = ""
                if row.contains(where: { !$0.trimmed.isEmpty }) { rows.append(row) }
                row = []
            } else { cell.append(ch) }
            i += 1
        }
        row.append(cell)
        if row.contains(where: { !$0.trimmed.isEmpty }) { rows.append(row) }
        return rows
    }
}
