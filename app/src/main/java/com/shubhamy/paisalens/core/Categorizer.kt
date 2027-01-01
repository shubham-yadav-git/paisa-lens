package com.shubhamy.paisalens.core

enum class Category(val label: String, val emoji: String, val isSpending: Boolean = true) {
    FOOD("Food & dining", "🍔"),
    GROCERIES("Groceries", "🛒"),
    SHOPPING("Shopping", "🛍️"),
    TRAVEL("Travel & transport", "🚕"),
    FUEL("Fuel", "⛽"),
    BILLS("Bills & utilities", "💡"),
    RECHARGE("Mobile & DTH", "📱"),
    ENTERTAINMENT("Entertainment", "🎬"),
    HEALTH("Health", "💊"),
    EDUCATION("Education", "📚"),
    RENT("Rent & housing", "🏠"),
    EMI("EMI & loans", "🏦"),
    INVESTMENT("Investments", "📈"),
    PEOPLE("Sent to people", "👥"),
    CASH("Cash withdrawal", "💵"),
    OTHER("Other", "🧾"),
    // Not spending:
    INCOME("Income", "💰", isSpending = false),
    REFUND("Refunds & cashback", "↩️", isSpending = false),
    CARD_BILL("Credit card bill", "💳", isSpending = false),
    WALLET("Wallet top-up", "👛", isSpending = false),
    TRANSFER("Own-account transfer", "🔁", isSpending = false),
}

/**
 * Rule-based, fully offline categorisation. User overrides (merchant key -> category)
 * are applied first and always win.
 */
object Categorizer {

    private val RULES: List<Pair<Category, Regex>> = listOf(
        Category.FOOD to "swiggy|zomato|eatsure|domino|pizza|mcdonald|kfc|burger|starbucks|cafe|restaurant|dhaba|chai|biryani|haldiram|subway|baskin|box8|faasos|bakery|sweets",
        Category.GROCERIES to "blinkit|grofers|zepto|bigbasket|instamart|dmart|jiomart|reliance fresh|more retail|spencer|nature.?s basket|kirana|grocery|milkbasket|country delight",
        Category.SHOPPING to "amazon|flipkart|myntra|ajio|meesho|nykaa|tata ?cliq|snapdeal|decathlon|ikea|croma|reliance digital|lenskart|firstcry|shoppers stop|lifestyle|westside|max fashion|zara|h&m|uniqlo",
        Category.TRAVEL to "uber|\\bola\\b|rapido|irctc|redbus|makemytrip|goibibo|cleartrip|ixigo|indigo|air ?india|vistara|akasa|spicejet|metro|fastag|namma yatri|blusmart|yulu|parking|toll",
        Category.FUEL to "petrol|fuel|hpcl|bpcl|indian ?oil|iocl|\\bshell\\b|nayara|hp pay",
        Category.BILLS to "electricity|bescom|msedcl|tata power|adani|torrent power|bses|water|\\bgas\\b|indane|bharat gas|broadband|act fibernet|hathway|excitel|bill ?desk|billdesk|insurance|\\blic\\b|policy|municipal|property tax",
        Category.RECHARGE to "recharge|jio|airtel|vodafone|\\bvi\\b|bsnl|tata ?play|dish ?tv|sun direct|d2h",
        Category.ENTERTAINMENT to "netflix|hotstar|prime video|spotify|youtube|bookmyshow|pvr|inox|sony ?liv|zee5|jiocinema|gaana|wynk|steam|playstation|xbox|apple\\.com|google ?play|audible",
        Category.HEALTH to "pharm|apollo|medplus|netmeds|1mg|tata 1mg|pharmeasy|hospital|clinic|diagnostic|\\blab\\b|practo|cult\\.?fit|cultfit|gym|dental",
        Category.EDUCATION to "school|college|university|byju|unacademy|udemy|coursera|vedantu|tuition|fees|academy|books",
        Category.RENT to "\\brent\\b|nobroker|nestaway|housing|society|maintenance|landlord|pg ",
        Category.EMI to "\\bemi\\b|loan|bajaj ?fin|home ?credit|lazypay|\\bsimpl\\b|slice|kreditbee|moneyview|navi|zestmoney|hdfc ?ltd",
        Category.INVESTMENT to "zerodha|groww|upstox|kuvera|paytm money|\\bcoin\\b|mutual fund|\\bsip\\b|nps|ppf|indmoney|smallcase|angel ?one|5paisa|etmoney|\\bgold\\b",
    ).map { (c, p) -> c to Regex(p, RegexOption.IGNORE_CASE) }

    /** "9876543210@ybl", "rahul.k@okaxis", "Rahul Kumar" -> a person, not a merchant. */
    private val PERSONAL_VPA = Regex("""^(?:\d{10}|[a-z]+(?:[._][a-z]+)*\d{0,4})@(?:ybl|ibl|axl|okaxis|okhdfcbank|okicici|oksbi|paytm|apl|upi|yapl|ptyes|ptsbi|ptaxis|pthdfc)$""", RegexOption.IGNORE_CASE)
    private val PERSON_NAME = Regex("""^[A-Z][a-z]+(?: [A-Z][a-z]*\.?){1,3}$""")

    /** Where a category came from (the "Why this?" category line). */
    enum class Why {
        /** The message's own kind: refund, card bill, wallet top-up, cash withdrawal. */
        KIND, TRANSFER,
        /** The user set every payment of this merchant. */
        OVERRIDE,
        /** Money in. */
        CREDIT,
        NO_NAME,
        /** The merchant name matched a rule. */
        RULE, PERSON, UNKNOWN,
    }

    private val BUSINESS_WORD = Regex("""\b(store|mart|shop|traders|enterprises|services|foods|ltd|pvt)\b""", RegexOption.IGNORE_CASE)

    /**
     * What a "use for all" choice is saved under: one payee, one direction, so choosing Food for what
     * you pay a friend leaves what they pay you as income. A name with no Latin letters (a number,
     * Hindi) is its own key; sharing the empty one would tie them all together.
     */
    fun overrideKey(name: String, direction: Direction): String =
        (if (direction == Direction.CREDIT) "in:" else "") + Similarity.key(name).ifEmpty { name.trim().lowercase() }

    fun categorize(
        counterparty: String?,
        direction: Direction,
        kind: Kind,
        isTransfer: Boolean = false,
        overrides: Map<String, Category> = emptyMap(),
    ): Category = explain(counterparty, direction, kind, isTransfer, overrides).first

    fun explain(
        counterparty: String?,
        direction: Direction,
        kind: Kind,
        isTransfer: Boolean = false,
        overrides: Map<String, Category> = emptyMap(),
    ): Pair<Category, Why> {
        if (isTransfer) return Category.TRANSFER to Why.TRANSFER
        when (kind) {
            Kind.REFUND, Kind.REVERSAL, Kind.CASHBACK -> return Category.REFUND to Why.KIND
            Kind.BILL_PAYMENT -> return Category.CARD_BILL to Why.KIND
            Kind.WALLET_TOPUP -> return Category.WALLET to Why.KIND
            Kind.CASH_WITHDRAWAL -> return Category.CASH to Why.KIND
            else -> {}
        }
        val name = counterparty?.trim().orEmpty()
        if (name.isNotEmpty()) overrides[overrideKey(name, direction)]?.let { return it to Why.OVERRIDE }
        if (direction == Direction.CREDIT) return Category.INCOME to Why.CREDIT
        if (name.isEmpty()) return Category.OTHER to Why.NO_NAME
        RULES.firstOrNull { (_, r) -> r.containsMatchIn(name) }?.let { return it.first to Why.RULE }
        if (PERSONAL_VPA.matches(name) || PERSON_NAME.matches(name) && !BUSINESS_WORD.containsMatchIn(name)) return Category.PEOPLE to Why.PERSON
        return Category.OTHER to Why.UNKNOWN
    }

    /** Shown when a payment has neither a name nor a known type. */
    const val UNNAMED = "Unknown"

    /**
     * What a transaction is called on screen: the payee, or without one how the money moved ("UPI payment").
     * For display only. Never save it as the counterparty: matching and categories rely on that being empty.
     */
    fun title(counterparty: String?, channel: Channel, kind: Kind, direction: Direction): String {
        if (!counterparty.isNullOrBlank()) return displayName(counterparty)
        // The kind first: a cash withdrawal's message often says "card" too.
        if (kind != Kind.PAYMENT && kind != Kind.FAILED) return kind.label
        val out = direction == Direction.DEBIT
        return when (channel) {
            Channel.UPI -> if (out) "UPI payment" else "UPI received"
            Channel.CARD -> if (out) "Card payment" else "Card credit"
            Channel.NETBANKING -> if (out) "Bank transfer" else "Bank transfer received"
            Channel.WALLET -> if (out) "Wallet payment" else "Wallet credit"
            Channel.ATM -> if (out) "ATM withdrawal" else "ATM deposit"
            Channel.OTHER -> UNNAMED
        }
    }

    /** Human-friendly merchant label: "swiggy8@ybl" -> "Swiggy", "AMAZON PAY INDIA" -> "Amazon Pay India". */
    fun displayName(counterparty: String?): String {
        val n = counterparty?.trim().orEmpty()
        if (n.isEmpty()) return UNNAMED
        val base = if ('@' in n) n.substringBefore('@').replace(Regex("""\d+$"""), "").replace(Regex("""[._]"""), " ") else n
        if (base.isBlank()) return n
        return base.trim().split(Regex("""\s+""")).joinToString(" ") { w ->
            if (w.length <= 3 && w.all { it.isUpperCase() }) w else w.lowercase().replaceFirstChar { it.uppercase() }
        }
    }
}
