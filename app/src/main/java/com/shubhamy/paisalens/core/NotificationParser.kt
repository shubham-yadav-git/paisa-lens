package com.shubhamy.paisalens.core

/**
 * Parses payment confirmations posted as notifications by UPI / wallet apps.
 * Only the packages listed in [APPS] are read; every other notification is ignored
 * without being stored.
 */
object NotificationParser {

    val APPS: Map<String, String> = mapOf(
        "com.phonepe.app" to "PhonePe",
        "com.google.android.apps.nbu.paisa.user" to "Google Pay",
        "net.one97.paytm" to "Paytm",
        "com.dreamplug.androidapp" to "CRED",
        "in.amazon.mShop.android.shopping" to "Amazon Pay",
        "in.org.npci.upiapp" to "BHIM",
        "com.mobikwik_new" to "MobiKwik",
        "com.myairtelapp" to "Airtel Thanks",
    )

    private val I = RegexOption.IGNORE_CASE
    private const val NUM = """(\d{1,3}(?:,\d{2,3})+(?:\.\d{1,2})?|\d+(?:\.\d{1,2})?)"""
    private const val CUR = """(?:₹|rs\.?|inr)\s*"""

    private data class Pattern(val regex: Regex, val direction: Direction, val nameGroup: Int = 2)

    private val PATTERNS = listOf(
        // "Paid ₹250 to Swiggy", "You paid ₹120.50 to Ramesh Kumar", "₹99 paid to Netflix"
        Pattern(Regex("""(?:you\s+)?(?:paid|sent)\s+$CUR$NUM\s+to\s+(.+?)(?:\s+(?:successfully|using|via|from|on)\b|[.!]|$)""", I), Direction.DEBIT),
        Pattern(Regex("""$CUR$NUM\s+(?:paid|sent)\s+(?:successfully\s+)?to\s+(.+?)(?:\s+(?:successfully|using|via|from|on)\b|[.!]|$)""", I), Direction.DEBIT),
        // "Payment of ₹500 to Zomato successful"
        Pattern(Regex("""payment\s+of\s+$CUR$NUM\s+to\s+(.+?)(?:\s+(?:is\s+)?(?:successful|completed|done)\b|[.!]|$)""", I), Direction.DEBIT),
        // "Received ₹500 from Rahul", "₹1,000 received from Priya", "Rahul sent you ₹500"
        Pattern(Regex("""received\s+$CUR$NUM\s+from\s+(.+?)(?:\s+(?:on|via|in)\b|[.!]|$)""", I), Direction.CREDIT),
        Pattern(Regex("""$CUR$NUM\s+received\s+from\s+(.+?)(?:\s+(?:on|via|in)\b|[.!]|$)""", I), Direction.CREDIT),
        Pattern(Regex("""^(.+?)\s+(?:sent|paid)\s+you\s+$CUR$NUM""", I), Direction.CREDIT, nameGroup = 1),
    )

    private val IGNORE = Regex("""request(?:ed|ing)?\s|reminder|offer|cashback up to|win\b|scratch card|due\b|pending|processing|failed|declined|bill (?:is )?generated""", I)
    private val REF = Regex("""(?:utr|upi ref(?:erence)?|ref(?:erence)?\s*(?:no|id)?|transaction id)\s*[:.\-]?\s*([A-Z0-9]{9,})""", I)

    /**
     * [notificationKey] is Android's StatusBarNotification key. Apps re-post / update the same
     * notification; keying the hash on it (not the post time) makes reposts duplicates while two
     * real identical payments (two separate notifications) stay distinct.
     */
    fun parse(packageName: String, title: String?, text: String?, timestamp: Long, notificationKey: String = timestamp.toString()): ParsedRecord? {
        if (packageName !in APPS) return null
        val combined = listOfNotNull(title, text).joinToString(" · ").replace(Regex("""\s+"""), " ").trim()
        if (combined.isEmpty() || IGNORE.containsMatchIn(combined)) return null
        for (segment in listOfNotNull(text, title, combined)) {
            for (p in PATTERNS) {
                val m = p.regex.find(segment) ?: continue
                val (amountStr, name) = if (p.nameGroup == 1) m.groupValues[2] to m.groupValues[1] else m.groupValues[1] to m.groupValues[2]
                val amount = Amounts.toPaise(amountStr) ?: continue
                if (amount <= 0) continue
                return ParsedRecord(
                    source = Source.NOTIFICATION,
                    sender = packageName,
                    timestamp = timestamp,
                    amountPaise = amount,
                    direction = p.direction,
                    channel = if (packageName == "net.one97.paytm" && combined.contains("wallet", true)) Channel.WALLET else Channel.UPI,
                    ref = REF.find(combined)?.groupValues?.get(1)?.uppercase(),
                    counterparty = name.trim().trim('.', '!', ' ').take(40).ifEmpty { null },
                    rawHash = rawHashOf(Source.NOTIFICATION, packageName, 0L, "$notificationKey|$combined"),
                    raw = combined,
                )
            }
        }
        return null
    }
}
