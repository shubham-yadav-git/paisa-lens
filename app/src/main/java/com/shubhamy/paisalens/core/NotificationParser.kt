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

    /** [nameGroup] 0: the layout names nobody. [strict]: the captured words must look like a name alone, else it's no payment. */
    private data class Pattern(val regex: Regex, val direction: Direction, val nameGroup: Int = 2, val strict: Boolean = false, val kind: Kind = Kind.PAYMENT)

    /** Where a name ends besides a closing word: "·", or a full stop before a space ("Amazon.in" and "Mr. Rao" keep theirs). */
    private const val STOP = """…|\.\.|[!](?:\s|$)|(?<!\b(?:mr|mrs|ms|dr|st|sri|smt|prof))\.(?:\s|$)|\s+·|$"""
    private const val NAME = """(.{1,80}?)"""
    private const val YOU = """(?:you\b|your\s+(?:[\w&]+\s+){0,3}(?:a/c|account|bank|wallet)\b)"""
    /** Sent "to you" or "to your … account" is not a payment out. */
    private val TO_ME = Regex("""^(?:you$|your\b.*\b(?:a/c|account)\b)""", I)
    /** The line ends here, or goes on only about how it was paid. */
    private const val TAIL = """(?=\s*[.!]?\s*(?:$|·|on\b|via\b|from\b|successfully\b))"""
    private const val AFTER = """(?:successfully|using|via|from|on)"""
    private val NOT_JUST_A_NAME = Regex("""\b(?:from|for|and|was|balance|cashback|earn\w*|returned|refund\w*|get|apply|loan|invite|refer\w*|win|offer|is|are|has|waiting|claim)\b""", I)

    private val PATTERNS = listOf(
        // "Rahul has sent ₹500 to you": money in, although it reads like "sent ₹500 to …".
        Pattern(Regex("""^([^·]{1,80}?)(?:\s+·)?\s+(?:has\s+)?(?:sent|paid)\s+$CUR$NUM\s+to\s+$YOU$TAIL""", I), Direction.CREDIT, nameGroup = 1, strict = true),
        // Title "Rohit", text "₹120 paid to you"
        Pattern(Regex("""^([^·]{1,80}?)\s+·\s+$CUR$NUM\s+(?:paid|sent)\s+to\s+you$TAIL""", I), Direction.CREDIT, nameGroup = 1, strict = true),
        // "Paid ₹250 to Swiggy", "You paid ₹120.50 to Ramesh Kumar", "₹99 paid to Netflix"
        Pattern(Regex("""(?:you\s+)?(?:paid|sent)\s+$CUR$NUM\s+to\s+$NAME(?=\s+$AFTER\b|$STOP)""", I), Direction.DEBIT),
        Pattern(Regex("""$CUR$NUM\s+(?:paid|sent)\s+(?:successfully\s+)?to\s+$NAME(?=\s+$AFTER\b|$STOP)""", I), Direction.DEBIT),
        // "Payment of ₹500 to Zomato successful"
        Pattern(Regex("""payment\s+of\s+$CUR$NUM\s+to\s+$NAME(?=\s+(?:is\s+)?(?:successful|completed|done)\b|$STOP)""", I), Direction.DEBIT),
        // "Paid ₹85 at Ganesh Medical Store"
        Pattern(Regex("""^(?:you\s+)?paid\s+$CUR$NUM\s+at\s+$NAME(?=\s+$AFTER\b|$STOP)""", I), Direction.DEBIT),
        // "Paid to Swiggy ₹250", "Money sent to Rahul - ₹500": the whole line, nothing else.
        Pattern(Regex("""^(?:you\s+|money\s+)?(?:paid|sent)\s+(?:successfully\s+)?to\s+((?:[^·.!?]|\.(?!\s)){1,60}?)\s*(?:[:\-–]\s*|\s)$CUR$NUM(?=\s*[.!]?\s*(?:$|·|successfully\b|via\b|using\b))""", I),
            Direction.DEBIT, nameGroup = 1, strict = true),
        // Title "₹250 paid successfully", text "To Swiggy"
        Pattern(Regex("""^$CUR$NUM\s+(?:paid|sent)(?:\s+successfully)?\s*[.!]?\s*·\s*(?:paid\s+|sent\s+)?to\s+$NAME(?=\s+$AFTER\b|$STOP)""", I), Direction.DEBIT, strict = true),
        // "Received ₹500 from Rahul", "₹1,000 received from Priya", "Rahul sent you ₹500"
        Pattern(Regex("""received\s+$CUR$NUM\s+from\s+$NAME(?=\s+(?:on|via|in)\b|$STOP)""", I), Direction.CREDIT),
        Pattern(Regex("""$CUR$NUM\s+received(?:\s+·)?\s+from\s+$NAME(?=\s+(?:on|via|in)\b|$STOP)""", I), Direction.CREDIT),
        // The layouts below start the line: adverts say "a credit of ₹…" and "₹… credited to your account" too.
        Pattern(Regex("""^(?:credit\s+of\s+$CUR$NUM|$CUR$NUM\s+credited)\s+from\s+$NAME(?=\s+(?:on|via|in)\b|$STOP)""", I), Direction.CREDIT, nameGroup = 3, strict = true),
        Pattern(Regex("""^(?:you(?:'ve|\s+have)?\s+)?received\s+$CUR$NUM\s+in\s+your\s+[^·.]{0,30}?(?:account|a/c|wallet)\s+from\s+$NAME(?=\s+(?:on|via)\b|$STOP)""", I), Direction.CREDIT),
        Pattern(Regex("""^([^·]{1,80}?)(?:\s+·)?\s+(?:has\s+)?(?:sent|paid)\s+you\s+$CUR$NUM""", I), Direction.CREDIT, nameGroup = 1),
        // Nobody named: still a payment.
        Pattern(Regex("""^$CUR$NUM\s+(?:has\s+been\s+)?credited\s+to\s+your\s+(?:bank\s+)?(?:account|a/c)(?=\s*[.!]?\s*$)""", I), Direction.CREDIT, nameGroup = 0),
        Pattern(Regex("""^(?:your\s+)?credit\s+card\s+bill\s+payment\s+of\s+$CUR$NUM\s+(?:is|was)\s+successful(?=\s*[.!]?\s*$)""", I), Direction.DEBIT, nameGroup = 0, kind = Kind.BILL_PAYMENT),
    )

    private val IGNORE = Regex("""request(?:ed|ing)?\s|reminder|offer|cashback up to|win\b|scratch card|due\b|pending|processing|failed|declined|bill (?:is )?generated""", I)
    private val REF = Regex("""(?:utr|upi ref(?:erence)?|ref(?:erence)?\s*(?:no|id)?|transaction id)\s*[:.\-]?\s*([A-Z0-9]{9,})""", I)

    /** The payee in a stored record's [raw] ("title · text"), when it still reads as the same payment. */
    fun payee(packageName: String, raw: String, amountPaise: Long, direction: Direction): String? {
        val title = raw.substringBefore(" · ", "").ifEmpty { null }
        val r = parse(packageName, title, if (title == null) raw else raw.substringAfter(" · "), 0)
        return r?.takeIf { it.amountPaise == amountPaise && it.direction == direction }?.counterparty
    }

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
                val amountStr = if (p.nameGroup == 3) m.groupValues[1].ifEmpty { m.groupValues[2] } else m.groupValues[if (p.nameGroup == 1) 2 else 1]
                val name = if (p.nameGroup == 0) "" else m.groupValues[p.nameGroup].trim()
                // "₹120 paid to you" alone says nothing about who paid: the title may.
                if (p.direction == Direction.DEBIT && TO_ME.containsMatchIn(name)) continue
                val payee = PayeeName.visible(PayeeName.of(name.take(40), packageName), combined)
                if (p.strict && (payee == null || NOT_JUST_A_NAME.containsMatchIn(name))) continue
                val amount = Amounts.toPaise(amountStr) ?: continue
                if (amount <= 0) continue
                return ParsedRecord(
                    source = Source.NOTIFICATION,
                    sender = packageName,
                    timestamp = timestamp,
                    amountPaise = amount,
                    direction = p.direction,
                    kind = p.kind,
                    channel = if (packageName == "net.one97.paytm" && combined.contains("wallet", true)) Channel.WALLET else Channel.UPI,
                    ref = REF.find(combined)?.groupValues?.get(1)?.uppercase(),
                    counterparty = payee,
                    rawHash = rawHashOf(Source.NOTIFICATION, packageName, 0L, "$notificationKey|$combined"),
                    raw = combined,
                )
            }
        }
        return null
    }
}
