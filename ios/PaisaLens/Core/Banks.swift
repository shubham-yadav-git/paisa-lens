import Foundation

/// Bank / card-issuer names from SMS sender IDs (docs/specs/money-assistant.md, sections 1 and 2).
enum Banks {
    /// Sender code (after cleaning) → display name. Card-only issuers are in the same table.
    static let BY_CODE: [String: String] = [
        "HDFCBK": "HDFC",
        "SBIUPI": "SBI", "SBIINB": "SBI", "CBSSBI": "SBI",
        "ICICIB": "ICICI", "ICICIT": "ICICI",
        "AXISBK": "Axis", "KOTAKB": "Kotak", "PNBSMS": "PNB", "BOBTXN": "Bank of Baroda",
        "CANBNK": "Canara", "UNIONB": "Union", "INDUSB": "IndusInd", "YESBNK": "Yes",
        "FEDBNK": "Federal", "AUBANK": "AU", "IDBIBK": "IDBI", "BOIIND": "Bank of India",
        "IDFCFB": "IDFC FIRST", "PAYTMB": "Paytm Payments Bank",
        "PLUXEE": "Pluxee", "SODEXO": "Pluxee", "ZETA": "Zeta",
        "SBICRD": "SBI Card", "AMEXIN": "Amex", "HSBCIN": "HSBC", "ONECRD": "OneCard", "RBLCRD": "RBL",
    ]

    /// Meal-card wallets, listed apart from bank accounts.
    static let MEAL_CARDS: Set<String> = ["Pluxee", "Zeta"]

    private static let PREFIX = Rx(#"^[A-Z]{2}-"#)
    private static let SUFFIX = Rx(#"-[STP]$"#)

    /// "AD-HDFCBK-S" → "HDFCBK".
    static func clean(_ sender: String) -> String {
        let s = sender.trimmed.uppercased()
        return SUFFIX.replace(PREFIX.replace(s, with: ""), with: "")
    }

    /// Pure mapping from the spec. Exact code first, then the longest known code the cleaned sender
    /// starts with ("ZETAAP" → Zeta); unknown → the cleaned sender.
    static func name(sender: String) -> String {
        let c = clean(sender)
        if let n = BY_CODE[c] { return n }
        if let k = BY_CODE.keys.filter({ c.hasPrefix($0) }).max(by: { $0.count < $1.count }) { return BY_CODE[k]! }
        return c
    }

    static func isKnown(sender: String) -> Bool { name(sender: sender) != clean(sender) }

    static func isMealCard(_ name: String) -> Bool { MEAL_CARDS.contains(name) }

    /// Full bank / issuer names as payment apps print them, longest first. Words that are also
    /// ordinary names ("Yes", "Union", "AU", "Federal") only count with "Bank" after them.
    private static let NAMES = Rx(#"\b(?:"# + [
        "central bank of india", "union bank of india", "state bank of india", "bank of baroda", "bank of india",
        "kotak mahindra bank", "kotak mahindra", "punjab national bank", "au small finance bank", "paytm payments bank",
        "american express", "idfc first bank", "indusind bank", "federal bank", "canara bank", "union bank", "state bank",
        "hdfc bank", "icici bank", "axis bank", "kotak bank", "idfc first", "idbi bank", "yes bank", "rbl bank", "au bank",
        "sbi card", "indusind", "onecard", "canara", "sodexo", "pluxee", "kotak", "icici", "hdfc", "axis", "idfc", "idbi",
        "hsbc", "amex", "zeta", "sbi", "pnb", "rbl",
    ].joined(separator: "|") + #")\b"#, ignoreCase: true)

    /// `text` with bank names taken out: what is left may name a person or a shop.
    static func removingNames(_ text: String) -> String { NAMES.replace(text, with: " ") }

    // MARK: iOS: messages without a sender

    /// Names found in the message text, checked in order (longer / more specific first).
    private static let IN_TEXT: [(Rx, String)] = [
        (Rx(#"\bSBI\s*Card\b"#, ignoreCase: true), "SBI Card"),
        (Rx(#"\bHDFC\b"#, ignoreCase: true), "HDFC"),
        (Rx(#"\bICICI\b"#, ignoreCase: true), "ICICI"),
        (Rx(#"\bAxis\b"#, ignoreCase: true), "Axis"),
        (Rx(#"\bKotak\b"#, ignoreCase: true), "Kotak"),
        (Rx(#"\bUnion Bank\b"#, ignoreCase: true), "Union"),
        (Rx(#"\bBank of Baroda\b|\bBoB\b"#, ignoreCase: true), "Bank of Baroda"),
        (Rx(#"\bBank of India\b"#, ignoreCase: true), "Bank of India"),
        (Rx(#"\bSBI\b|\bState Bank\b"#, ignoreCase: true), "SBI"),
        (Rx(#"\bPNB\b|\bPunjab National\b"#, ignoreCase: true), "PNB"),
        (Rx(#"\bCanara\b"#, ignoreCase: true), "Canara"),
        (Rx(#"\bIndusInd\b"#, ignoreCase: true), "IndusInd"),
        (Rx(#"\bYes Bank\b"#, ignoreCase: true), "Yes"),
        (Rx(#"\bFederal Bank\b"#, ignoreCase: true), "Federal"),
        (Rx(#"\bAU (?:Small Finance )?Bank\b"#, ignoreCase: true), "AU"),
        (Rx(#"\bIDBI\b"#, ignoreCase: true), "IDBI"),
        (Rx(#"\bIDFC\b"#, ignoreCase: true), "IDFC FIRST"),
        (Rx(#"\bPaytm Payments Bank\b"#, ignoreCase: true), "Paytm Payments Bank"),
        (Rx(#"\bPluxee\b|\bSodexo\b"#, ignoreCase: true), "Pluxee"),
        (Rx(#"\bZeta\b"#, ignoreCase: true), "Zeta"),
        (Rx(#"\bAmex\b|\bAmerican Express\b"#, ignoreCase: true), "Amex"),
        (Rx(#"\bHSBC\b"#, ignoreCase: true), "HSBC"),
        (Rx(#"\bOneCard\b"#, ignoreCase: true), "OneCard"),
        (Rx(#"\bRBL\b"#, ignoreCase: true), "RBL"),
    ]

    static func guess(fromText text: String) -> String? { IN_TEXT.first { $0.0.contains(text) }?.1 }

    /// iOS addition: the Shortcut often gives no sender (stored as IOSMSG / PASTED) and statement rows
    /// carry a file name. For those, the bank is read from the text; business senders follow the spec.
    static func displayName(sender: String, body: String) -> String {
        if SmsParser.isBusinessSender(sender) && sender != SmsParser.UNKNOWN_SENDER && sender != SmsParser.PASTE_SENDER {
            return name(sender: sender)
        }
        return guess(fromText: sender + " " + body) ?? "Account"
    }
}
