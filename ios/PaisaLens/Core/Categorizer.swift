import Foundation

enum Category: String, Codable, CaseIterable, Identifiable {
    case FOOD, GROCERIES, SHOPPING, TRAVEL, FUEL, BILLS, RECHARGE, ENTERTAINMENT, HEALTH, EDUCATION, RENT, EMI,
         INVESTMENT, PEOPLE, CASH, OTHER
    // Not spending:
    case INCOME, REFUND, CARD_BILL, WALLET, TRANSFER

    var id: String { rawValue }

    var label: String {
        switch self {
        case .FOOD: "Food & dining"
        case .GROCERIES: "Groceries"
        case .SHOPPING: "Shopping"
        case .TRAVEL: "Travel & transport"
        case .FUEL: "Fuel"
        case .BILLS: "Bills & utilities"
        case .RECHARGE: "Mobile & DTH"
        case .ENTERTAINMENT: "Entertainment"
        case .HEALTH: "Health"
        case .EDUCATION: "Education"
        case .RENT: "Rent & housing"
        case .EMI: "EMI & loans"
        case .INVESTMENT: "Investments"
        case .PEOPLE: "Sent to people"
        case .CASH: "Cash withdrawal"
        case .OTHER: "Other"
        case .INCOME: "Income"
        case .REFUND: "Refunds & cashback"
        case .CARD_BILL: "Credit card bill"
        case .WALLET: "Wallet top-up"
        case .TRANSFER: "Own-account transfer"
        }
    }

    var emoji: String {
        switch self {
        case .FOOD: "🍔"
        case .GROCERIES: "🛒"
        case .SHOPPING: "🛍️"
        case .TRAVEL: "🚕"
        case .FUEL: "⛽"
        case .BILLS: "💡"
        case .RECHARGE: "📱"
        case .ENTERTAINMENT: "🎬"
        case .HEALTH: "💊"
        case .EDUCATION: "📚"
        case .RENT: "🏠"
        case .EMI: "🏦"
        case .INVESTMENT: "📈"
        case .PEOPLE: "👥"
        case .CASH: "💵"
        case .OTHER: "🧾"
        case .INCOME: "💰"
        case .REFUND: "↩️"
        case .CARD_BILL: "💳"
        case .WALLET: "👛"
        case .TRANSFER: "🔁"
        }
    }

    var isSpending: Bool {
        switch self {
        case .INCOME, .REFUND, .CARD_BILL, .WALLET, .TRANSFER: false
        default: true
        }
    }
}

/// Rule-based, fully offline categorisation. User overrides (merchant key -> category) win.
enum Categorizer {
    private static let RULE_SOURCES: [(Category, String)] = [
        (.FOOD, "swiggy|zomato|eatsure|domino|pizza|mcdonald|kfc|burger|starbucks|cafe|restaurant|dhaba|chai|biryani|haldiram|subway|baskin|box8|faasos|bakery|sweets"),
        (.GROCERIES, "blinkit|grofers|zepto|bigbasket|instamart|dmart|jiomart|reliance fresh|more retail|spencer|nature.?s basket|kirana|grocery|milkbasket|country delight"),
        (.SHOPPING, "amazon|flipkart|myntra|ajio|meesho|nykaa|tata ?cliq|snapdeal|decathlon|ikea|croma|reliance digital|lenskart|firstcry|shoppers stop|lifestyle|westside|max fashion|zara|h&m|uniqlo"),
        (.TRAVEL, #"uber|\bola\b|rapido|irctc|redbus|makemytrip|goibibo|cleartrip|ixigo|indigo|air ?india|vistara|akasa|spicejet|metro|fastag|namma yatri|blusmart|yulu|parking|toll"#),
        (.FUEL, #"petrol|fuel|hpcl|bpcl|indian ?oil|iocl|\bshell\b|nayara|hp pay"#),
        (.BILLS, #"electricity|bescom|msedcl|tata power|adani|torrent power|bses|water|\bgas\b|indane|bharat gas|broadband|act fibernet|hathway|excitel|bill ?desk|billdesk|insurance|\blic\b|policy|municipal|property tax"#),
        (.RECHARGE, #"recharge|jio|airtel|vodafone|\bvi\b|bsnl|tata ?play|dish ?tv|sun direct|d2h"#),
        (.ENTERTAINMENT, #"netflix|hotstar|prime video|spotify|youtube|bookmyshow|pvr|inox|sony ?liv|zee5|jiocinema|gaana|wynk|steam|playstation|xbox|apple\.com|google ?play|audible"#),
        (.HEALTH, #"pharm|apollo|medplus|netmeds|1mg|tata 1mg|pharmeasy|hospital|clinic|diagnostic|\blab\b|practo|cult\.?fit|cultfit|gym|dental"#),
        (.EDUCATION, "school|college|university|byju|unacademy|udemy|coursera|vedantu|tuition|fees|academy|books"),
        (.RENT, #"\brent\b|nobroker|nestaway|housing|society|maintenance|landlord|pg "#),
        (.EMI, #"\bemi\b|loan|bajaj ?fin|home ?credit|lazypay|\bsimpl\b|slice|kreditbee|moneyview|navi|zestmoney|hdfc ?ltd"#),
        (.INVESTMENT, #"zerodha|groww|upstox|kuvera|paytm money|\bcoin\b|mutual fund|\bsip\b|nps|ppf|indmoney|smallcase|angel ?one|5paisa|etmoney|\bgold\b"#),
    ]
    private static let RULES: [(Category, Rx)] = RULE_SOURCES.map { ($0.0, Rx($0.1, ignoreCase: true)) }

    /// "9876543210@ybl", "rahul.k@okaxis" -> a person, not a merchant.
    private static let PERSONAL_VPA = Rx(#"^(?:\d{10}|[a-z]+(?:[._][a-z]+)*\d{0,4})@(?:ybl|ibl|axl|okaxis|okhdfcbank|okicici|oksbi|paytm|apl|upi|yapl|ptyes|ptsbi|ptaxis|pthdfc)$"#, ignoreCase: true)
    private static let PERSON_NAME = Rx(#"^[A-Z][a-z]+(?: [A-Z][a-z]*\.?){1,3}$"#)
    private static let BUSINESS_WORD = Rx(#"\b(store|mart|shop|traders|enterprises|services|foods|ltd|pvt)\b"#, ignoreCase: true)

    /// Where a category came from (the "Why this?" category line).
    enum Why: Equatable {
        /// The message's own kind: refund, card bill, wallet top-up, cash withdrawal.
        case kind, transfer
        /// The user set every payment of this merchant.
        case override
        /// Money in.
        case credit
        case noName
        /// The merchant name matched a rule.
        case rule
        case person, unknown
    }

    static func categorize(_ counterparty: String?, _ direction: Direction, _ kind: Kind, isTransfer: Bool = false,
                           overrides: [String: Category] = [:]) -> Category {
        explain(counterparty, direction, kind, isTransfer: isTransfer, overrides: overrides).category
    }

    static func explain(_ counterparty: String?, _ direction: Direction, _ kind: Kind, isTransfer: Bool = false,
                        overrides: [String: Category] = [:]) -> (category: Category, why: Why) {
        if isTransfer { return (.TRANSFER, .transfer) }
        switch kind {
        case .REFUND, .REVERSAL, .CASHBACK: return (.REFUND, .kind)
        case .BILL_PAYMENT: return (.CARD_BILL, .kind)
        case .WALLET_TOPUP: return (.WALLET, .kind)
        case .CASH_WITHDRAWAL: return (.CASH, .kind)
        default: break
        }
        let name = counterparty?.trimmed ?? ""
        if !name.isEmpty, let o = overrides[Similarity.key(name)] { return (o, .override) }
        if direction == .CREDIT { return (.INCOME, .credit) }
        if name.isEmpty { return (.OTHER, .noName) }
        if let r = RULES.first(where: { $0.1.contains(name) }) { return (r.0, .rule) }
        if PERSONAL_VPA.matches(name) || (PERSON_NAME.matches(name) && !BUSINESS_WORD.contains(name)) { return (.PEOPLE, .person) }
        return (.OTHER, .unknown)
    }

    private static let TRAILING_DIGITS = Rx(#"\d+$"#)
    private static let DOT_UNDERSCORE = Rx("[._]")

    /// "swiggy8@ybl" -> "Swiggy", "AMAZON PAY INDIA" -> "Amazon Pay India".
    static func displayName(_ counterparty: String?) -> String {
        let n = counterparty?.trimmed ?? ""
        if n.isEmpty { return "Unknown" }
        let base: String
        if n.contains("@") {
            let before = String(n.split(separator: "@", maxSplits: 1, omittingEmptySubsequences: false)[0])
            base = DOT_UNDERSCORE.replace(TRAILING_DIGITS.replace(before, with: ""), with: " ")
        } else { base = n }
        if base.trimmed.isEmpty { return n }
        return base.trimmed.split(whereSeparator: { $0.isWhitespace }).map { w -> String in
            if w.count <= 3 && w.allSatisfy({ $0.isUppercase }) { return String(w) }
            let l = w.lowercased()
            return l.prefix(1).uppercased() + l.dropFirst()
        }.joined(separator: " ")
    }
}
