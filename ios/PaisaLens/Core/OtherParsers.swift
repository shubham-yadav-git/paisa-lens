import Foundation

/// Port of NotificationParser.kt. iOS cannot read other apps' notifications, so on iPhone this is
/// used for text the user pastes from a payment app ("Paid ₹250 to Swiggy") and to keep records
/// restored from an Android backup meaningful.
enum NotificationParser {
    static let APPS: [String: String] = [
        "com.phonepe.app": "PhonePe",
        "com.google.android.apps.nbu.paisa.user": "Google Pay",
        "net.one97.paytm": "Paytm",
        "com.dreamplug.androidapp": "CRED",
        "in.amazon.mShop.android.shopping": "Amazon Pay",
        "in.org.npci.upiapp": "BHIM",
        "com.mobikwik_new": "MobiKwik",
        "com.myairtelapp": "Airtel Thanks",
    ]

    private static let NUM = Amounts.NUM
    private static let CUR = #"(?:₹|rs\.?|inr)\s*"#

    private struct Pattern { let regex: Rx; let direction: Direction; var nameGroup = 2 }

    private static let PATTERNS: [Pattern] = [
        Pattern(regex: Rx(#"(?:you\s+)?(?:paid|sent)\s+"# + CUR + NUM + #"\s+to\s+(.+?)(?:\s+(?:successfully|using|via|from|on)\b|[.!]|$)"#, ignoreCase: true), direction: .DEBIT),
        Pattern(regex: Rx(CUR + NUM + #"\s+(?:paid|sent)\s+(?:successfully\s+)?to\s+(.+?)(?:\s+(?:successfully|using|via|from|on)\b|[.!]|$)"#, ignoreCase: true), direction: .DEBIT),
        Pattern(regex: Rx(#"payment\s+of\s+"# + CUR + NUM + #"\s+to\s+(.+?)(?:\s+(?:is\s+)?(?:successful|completed|done)\b|[.!]|$)"#, ignoreCase: true), direction: .DEBIT),
        Pattern(regex: Rx(#"received\s+"# + CUR + NUM + #"\s+from\s+(.+?)(?:\s+(?:on|via|in)\b|[.!]|$)"#, ignoreCase: true), direction: .CREDIT),
        Pattern(regex: Rx(CUR + NUM + #"\s+received\s+from\s+(.+?)(?:\s+(?:on|via|in)\b|[.!]|$)"#, ignoreCase: true), direction: .CREDIT),
        Pattern(regex: Rx(#"^(.+?)\s+(?:sent|paid)\s+you\s+"# + CUR + NUM, ignoreCase: true), direction: .CREDIT, nameGroup: 1),
    ]

    private static let IGNORE = Rx(#"request(?:ed|ing)?\s|reminder|offer|cashback up to|win\b|scratch card|due\b|pending|processing|failed|declined|bill (?:is )?generated"#, ignoreCase: true)
    private static let REF = Rx(#"(?:utr|upi ref(?:erence)?|ref(?:erence)?\s*(?:no|id)?|transaction id)\s*[:.\-]?\s*([A-Z0-9]{9,})"#, ignoreCase: true)

    static func parse(packageName: String, title: String?, text: String?, timestamp: Int64, notificationKey: String? = nil) -> ParsedRecord? {
        guard APPS[packageName] != nil else { return nil }
        let key = notificationKey ?? String(timestamp)
        let combined = [title, text].compactMap { $0 }.joined(separator: " · ").collapseSpaces()
        if combined.isEmpty || IGNORE.contains(combined) { return nil }
        for segment in [text, title, combined].compactMap({ $0 }) {
            for p in PATTERNS {
                guard let m = p.regex.find(segment) else { continue }
                let (amountStr, name) = p.nameGroup == 1 ? (m.g(2), m.g(1)) : (m.g(1), m.g(2))
                guard let amount = Amounts.toPaise(amountStr), amount > 0 else { continue }
                let n = String(name.trimmed.trimChars(".! ").prefix(40))
                return ParsedRecord(
                    source: .NOTIFICATION, sender: packageName, timestamp: timestamp, amountPaise: amount,
                    direction: p.direction,
                    channel: (packageName == "net.one97.paytm" && combined.lowercased().contains("wallet")) ? .WALLET : .UPI,
                    ref: REF.find(combined)?.g(1).uppercased(),
                    counterparty: n.isEmpty ? nil : n,
                    rawHash: rawHashOf(.NOTIFICATION, packageName, 0, "\(key)|\(combined)"),
                    raw: combined
                )
            }
        }
        return nil
    }
}

/// Port of OrderParser.kt: an order confirmation the user pastes links to its payment.
enum OrderParser {
    private static let SHOPS = ["Amazon", "Flipkart", "Myntra", "Swiggy", "Zomato", "Blinkit", "Zepto", "BigBasket", "Nykaa", "Ajio", "Meesho", "JioMart", "Uber", "Ola", "MakeMyTrip", "IRCTC", "BookMyShow", "Tata CLiQ", "Croma", "Instamart"]
    private static let TOTAL = Rx(#"(?:order total|grand total|total amount|amount paid|total paid|total payable|net amount|bill total|you paid|total)\s*[:\-]?\s*(?:₹|rs\.?|inr)\s*"# + Amounts.NUM, ignoreCase: true)
    private static let ORDER_ID = Rx(#"order\s*(?:id|no\.?|number|#)\s*[:#]?\s*([A-Z0-9\-]{6,})"#, ignoreCase: true)

    static func parse(_ text: String, timestamp: Int64) -> ParsedRecord? {
        let clean = text.collapseSpaces()
        guard let m = TOTAL.findAll(clean).last, let amount = Amounts.toPaise(m.g(1)) else { return nil }
        guard let shop = SHOPS.first(where: { clean.range(of: $0, options: .caseInsensitive) != nil }) else { return nil }
        let orderId = ORDER_ID.find(clean)?.g(1)
        return ParsedRecord(
            source: .ORDER, sender: shop, timestamp: timestamp, amountPaise: amount, direction: .DEBIT,
            counterparty: shop,
            rawHash: rawHashOf(.ORDER, shop, 0, orderId ?? String(clean.prefix(500))),
            raw: String(clean.prefix(2000))
        )
    }
}
