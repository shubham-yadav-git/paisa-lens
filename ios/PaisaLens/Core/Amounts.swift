import Foundation

enum Amounts {
    /// Currency marker followed by an Indian- or western-grouped number.
    static let NUM = #"(\d{1,3}(?:,\d{2,3})+(?:\.\d{1,2})?|\d+(?:\.\d{1,2})?)"#
    static let CURRENCY_AMOUNT = Rx(#"(?:rs\.?|inr|₹)\s*[:.]?\s*"# + NUM, ignoreCase: true)
    static let AMOUNT_THEN_CURRENCY = Rx(NUM + #"\s*(?:rs\.?|inr|₹)"#, ignoreCase: true)

    /// "1,23,456.5" -> 12345650 paise. Nil for blanks/garbage.
    static func toPaise(_ number: String) -> Int64? {
        let clean = number.replacingOccurrences(of: ",", with: "").replacingOccurrences(of: " ", with: "").trimmed
        if clean.isEmpty { return nil }
        let parts = clean.split(separator: ".", omittingEmptySubsequences: false).map(String.init)
        if parts.count > 2 { return nil }
        guard parts[0].allSatisfy({ $0.isASCII && $0.isNumber }) || parts[0].isEmpty,
              let rupees = Int64(parts[0].isEmpty ? "0" : parts[0]) else { return nil }
        var paise: Int64 = 0
        if parts.count == 2 {
            let f = parts[1]
            if f.isEmpty { paise = 0 }
            else {
                guard f.allSatisfy({ $0.isASCII && $0.isNumber }) else { return nil }
                if f.count == 1 { paise = Int64(f)! * 10 } else { paise = Int64(String(f.prefix(2)))! }
            }
        }
        return rupees * 100 + paise
    }

    /// First currency-marked amount in the text, in paise.
    static func firstAmount(_ text: String) -> Int64? {
        if let m = CURRENCY_AMOUNT.find(text), let p = toPaise(m.g(1)) { return p }
        if let m = AMOUNT_THEN_CURRENCY.find(text) { return toPaise(m.g(1)) }
        return nil
    }

    /// 12345650 -> "₹1,23,456.50" (Indian grouping).
    static func format(_ paise: Int64) -> String {
        let neg = paise < 0
        let abs = Swift.abs(paise)
        let rupees = abs / 100
        let p = abs % 100
        let s = String(rupees)
        let grouped: String
        if s.count <= 3 { grouped = s } else {
            let head = String(s.dropLast(3))
            var groups: [String] = []
            var h = Substring(head)
            while h.count > 2 { groups.insert(String(h.suffix(2)), at: 0); h = h.dropLast(2) }
            if !h.isEmpty { groups.insert(String(h), at: 0) }
            grouped = groups.joined(separator: ",") + "," + s.suffix(3)
        }
        let body = p == 0 ? grouped : "\(grouped).\(String(format: "%02d", p))"
        return (neg ? "-₹" : "₹") + body
    }

    /// Compact label for charts: ₹1.2L, ₹45k.
    static func short(_ paise: Int64) -> String {
        let r = Double(paise) / 100
        if r >= 100_000 { return String(format: "₹%.1fL", r / 100_000) }
        if r >= 1_000 { return String(format: "₹%.0fk", r / 1_000) }
        return String(format: "₹%.0f", r)
    }
}
