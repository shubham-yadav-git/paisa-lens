import Foundation

/// What to tell the user when a PDF didn't read cleanly (same words as Android).
enum ImportNotice {
    static let NOT_ENGLISH = "This statement isn't in English. Switch the app's language to English, download the statement again and import that."
    static let NOTHING = "No transactions found in this PDF. If your bank or app offers a CSV or Excel download, import that instead."
    static let UNREADABLE_PDF = "Couldn't read that PDF. If it's a scanned image, ask your bank for a CSV or Excel statement."

    /// The copy action is offered for these: nothing read, rows that couldn't be read, or totals that don't add up.
    static func needsReport(_ r: StatementImporter.Report) -> Bool {
        r.records.isEmpty || r.sumMismatch || (r.reader == GooglePayReader.READER && r.skippedRows > 0)
    }

    /// Nil when there is nothing to add to the usual import summary.
    static func message(_ r: StatementImporter.Report) -> String? {
        let left = r.skippedStatus
        let leftOut: String? = left == 0 ? nil : "\(left) failed or pending \(left == 1 ? "payment was" : "payments were") not imported."
        if r.records.isEmpty {
            if r.notEnglish { return NOT_ENGLISH }
            if let leftOut, r.skippedRows == 0 { return "No completed payments to import. \(leftOut)" }
            return NOTHING
        }
        var parts: [String] = []
        if r.skippedRows > 0 && (r.sumMismatch || r.reader == GooglePayReader.READER) {
            parts.append("Read \(r.records.count) of about \(r.records.count + r.skippedRows) payments; \(r.skippedRows) couldn't be read — see skipped lines.")
        } else if r.sumMismatch {
            var read: [String] = [], says: [String] = []
            if let s = r.expectedSentPaise, s != r.readSentPaise { read.append("\(Amounts.format(r.readSentPaise)) sent"); says.append("\(Amounts.format(s)) sent") }
            if let g = r.expectedReceivedPaise, g != r.readReceivedPaise { read.append("\(Amounts.format(r.readReceivedPaise)) received"); says.append("\(Amounts.format(g)) received") }
            parts.append("The payments read add up to \(read.joined(separator: " and ")), but the statement says \(says.joined(separator: " and ")).")
        }
        if let leftOut { parts.append(leftOut) }
        return parts.isEmpty ? nil : parts.joined(separator: " ")
    }
}

/// The layout of a statement with everything private removed, for the user to paste to the developer:
/// letters become a / A (except a short list of words statements are built from), digits become 9.
/// Nothing is sent anywhere. Same output as LayoutReport in Kotlin for the same input.
enum LayoutReport {
    static let MAX_LINES = 80
    private static let MAX_LINE_CHARS = 160

    private static let WORDS: Set<String> = [
        "paid", "to", "from", "received", "sent", "self", "transfer", "upi", "transaction", "txn", "ref", "id", "utr", "by",
        "debited", "credited", "google", "pay", "statement", "page", "of", "date", "time", "amount", "details", "failed",
        "pending", "refund", "cashback", "am", "pm", "rs", "inr", "bank",
        "jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "sept", "oct", "nov", "dec",
        "january", "february", "march", "april", "june", "july", "august", "september", "october", "november", "december",
    ]

    /// Labels as they look when extraction loses the spaces; longest first.
    private static let JOINED = [
        "moneyreceivedfrom", "upitransactionid", "selftransferfrom", "transactionstatement", "selftransferto", "upitransaction",
        "transactionid", "receivedfrom", "moneysentto", "cashbackfrom", "debitedfrom", "refundfrom", "creditedto", "upirefno",
        "paidvia", "paidto", "paidby", "sentto",
    ]

    private static let KEPT_SYMBOLS = Set("₹₨\u{FFFD}−–—•·".unicodeScalars.map(\.value))

    private static func isLetter(_ c: Unicode.Scalar) -> Bool {
        switch c.properties.generalCategory {
        case .uppercaseLetter, .lowercaseLetter, .titlecaseLetter, .modifierLetter, .otherLetter,
             .nonspacingMark, .spacingMark, .enclosingMark: return true
        default: return false
        }
    }

    private static func isNumber(_ c: Unicode.Scalar) -> Bool {
        switch c.properties.generalCategory {
        case .decimalNumber, .letterNumber, .otherNumber: return true
        default: return false
        }
    }

    static func mask(_ line: String) -> String {
        let cps = Array(line.unicodeScalars)
        var out = String.UnicodeScalarView()
        var i = 0
        while i < cps.count {
            let c = cps[i]
            if isLetter(c) {
                var j = i
                while j < cps.count && isLetter(cps[j]) { j += 1 }
                var run = String.UnicodeScalarView()
                run.append(contentsOf: cps[i..<j])
                let lower = String(run).lowercased()
                // "Ò" alone is what a rupee sign turns into in some fonts.
                let keep = WORDS.contains(lower) || (j - i == 1 && c.value == 0xD2)
                    ? j - i
                    : JOINED.first { lower.unicodeScalars.starts(with: $0.unicodeScalars) }?.count ?? 0
                for k in i..<j {
                    let type = cps[k].properties.generalCategory
                    if k - i < keep { out.append(cps[k]) }
                    else { out.append(type == .uppercaseLetter || type == .titlecaseLetter ? "A" : "a") }
                }
                i = j
                continue
            }
            if isNumber(c) { out.append("9") }
            else {
                switch c.value {
                case 9, 0x20...0x7E: out.append(c)
                // Odd spaces and invisible characters are what break readers, so they stay visible.
                case 0xA0, 0x2000...0x200A, 0x202F, 0x205F, 0x3000: out.append("~")
                case 0xAD, 0x200B...0x200F, 0x2060...0x2064, 0xFEFF: out.append("^")
                default: out.append(KEPT_SYMBOLS.contains(c.value) ? c : "*")
                }
            }
            i += 1
        }
        return String(out)
    }

    static func build(text: String, pages: Int, reader: String, rows: Int, skipped: [String: Int], totals: String, notEnglish: Bool = false) -> String {
        let lines = text.replacingOccurrences(of: "\r\n", with: "\n").replacingOccurrences(of: "\r", with: "\n")
            .components(separatedBy: "\n").map { $0.trimmingCharacters(in: CharacterSet(charactersIn: " \t")) }.filter { !$0.isEmpty }
        let reasons = skipped.filter { $0.value > 0 }.sorted { $0.key < $1.key }.map { "\($0.key)=\($0.value)" }.joined(separator: ", ")
        var out = ["Paisa Lens layout report v1", "pages: \(pages)", "lines: \(lines.count)", "reader: \(reader.isEmpty ? "none" : reader)",
                   "rows: \(rows)", "skipped: \(reasons.isEmpty ? "none" : reasons)", "totals: \(totals)"]
        if notEnglish { out.append("problem: not English") }
        out.append("---")
        out += lines.prefix(MAX_LINES).map { line in
            var v = String.UnicodeScalarView()
            v.append(contentsOf: mask(line).unicodeScalars.prefix(MAX_LINE_CHARS))
            return String(v)
        }
        return out.joined(separator: "\n")
    }

    /// The report when no statement came out of the file.
    static func failure(stage: String, pages: Int) -> String {
        build(text: "", pages: pages, reader: "none", rows: 0, skipped: ["failed at \(stage)": 1], totals: "none")
    }

    /// The report for a parsed statement.
    static func of(text: String, pages: Int, _ r: StatementImporter.Report) -> String {
        var reasons = r.skipReasons
        let other = r.skippedRows - reasons.values.reduce(0, +)
        if other > 0 { reasons["unread"] = other }
        reasons["status"] = r.skippedStatus
        let totals = r.expectedSentPaise == nil && r.expectedReceivedPaise == nil ? "none" : (r.sumMismatch ? "mismatch" : "match")
        return build(text: text, pages: pages, reader: r.reader, rows: r.records.count, skipped: reasons, totals: totals, notEnglish: r.notEnglish)
    }
}
