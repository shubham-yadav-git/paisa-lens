package com.shubhamy.paisalens.core

/**
 * Bank alert and order confirmation emails, from email-app notifications or a Google Takeout
 * export. Same rules as the iOS EmailParser.swift:
 *
 * Strict by design: anything that isn't clearly a bank transaction alert or an order
 * confirmation is dropped in memory and never stored. Emails never go to the review queue.
 *
 * Records use existing sources so backups stay compatible across platforms:
 * bank alerts become [Source.NOTIFICATION] records (linked to the SMS of the same payment by
 * the matcher), order confirmations become [Source.ORDER] records linked to their payment.
 */
object EmailParser {
    const val SENDER_PREFIX = "email:"
    private const val MAX_CHARS = 4000
    /** Passes the SMS parser's business-sender check; the text must still look like a bank alert. */
    private const val PARSE_SENDER = "EMAILX"
    private val I = RegexOption.IGNORE_CASE

    private val IGNORE_SUBJECT = Regex("""\boffers?\b|\bsale\b|\bdeals?\b|cashback up to|pre-?approved|eligible|apply now|\bwin\b|statement|\bdue\b|reminder|password|\botp\b|verification|newsletter|webinar""", I)
    private val NOISE_SENTENCE = Regex("""never share|do not share|don'?t share|not share your|beware|fraud|phishing|disclaimer|confidential|system[- ]generated|do not reply|don'?t reply|unsubscribe|privacy policy|terms (?:and|&) conditions|\boffers?\b|cashback|click|download (?:the|our)|call (?:us|our)|customer care|helpline|toll[- ]free|if you (?:have not|did not|didn'?t) (?:done|do|make|made|authori[sz]e)|report (?:it|this)|block your""", I)
    private val SENTENCE_BREAK = Regex("""(?<=[.!?])\s+(?=[A-Z])|\s*\n+\s*""")
    private val ORDER_WORDS = Regex("""order (?:placed|confirmed|confirmation|summary|details|receipt)|thank(?:s| you) for (?:your )?(?:order|shopping)|your order\b|ordered:|invoice|payment receipt|booking (?:confirmed|confirmation)|e-?ticket|trip receipt|ride receipt""", I)
    private val BANK_EVIDENCE = Regex("""\b(?:a/c|acct|account|card|upi|vpa|ref(?:no)?|rrn|utr|txn|neft|imps|rtgs|atm|avl|bal)\b|@[a-z]{2,}""", I)
    private val LONG_REF = Regex("""(?:utr|rrn|ref(?:erence)?)\b[^0-9]{0,40}(\d{12})\b""", I)
    private val TAG = Regex("""<[^>]{0,500}>""")
    private val STYLE = Regex("""<(style|script|head)\b[\s\S]*?</\1>""", I)
    private val EMAIL_ADDR = Regex("""[A-Z0-9._%+\-]+@([A-Z0-9.\-]+\.[A-Z]{2,})""", I)
    private val SPACES = Regex("""\s+""")
    private val ENTITIES = listOf("&nbsp;" to " ", "&amp;" to "&", "&#8377;" to "₹", "&#x20b9;" to "₹", "&rsquo;" to "'", "&quot;" to "\"", "&lt;" to "<", "&gt;" to ">")

    /** Plain text from an email body that may be HTML. */
    fun clean(body: String): String {
        var t = body
        if (t.contains('<') && TAG.containsMatchIn(t)) {
            t = STYLE.replace(t, " ")
            t = TAG.replace(t, " ")
            for ((e, c) in ENTITIES) t = t.replace(e, c, ignoreCase = true)
        }
        return t.replace(SPACES, " ").trim().take(MAX_CHARS)
    }

    /** The email without footer, disclaimer and cross-sell sentences. */
    fun essentials(body: String): String {
        var t = body.replace("\r", "\n")
        if (t.contains('<')) t = t.replace("<br", "\n<br", true).replace("</p>", "</p>\n", true).replace("</tr>", "</tr>\n", true)
        return SENTENCE_BREAK.split(t).map(::clean).filter { it.isNotEmpty() && !NOISE_SENTENCE.containsMatchIn(it) }
            .joinToString(" ").take(MAX_CHARS)
    }

    /** "HDFC Bank <alerts@hdfcbank.net>" -> "hdfcbank.net". */
    fun domain(sender: String?): String? = sender?.let { EMAIL_ADDR.find(it)?.groupValues?.get(1)?.lowercase() }

    fun parse(sender: String?, subject: String?, body: String, timestamp: Long): ParsedRecord? {
        val subj = subject?.let(::clean).orEmpty()
        val raw = clean(body)
        val full = if (subj.isEmpty()) raw else "$subj · $raw"
        if (full.isEmpty()) return null
        val dom = domain(sender)
        // Notifications give a display name ("HDFC Bank InstaAlerts"), exports an address.
        val senderKey = SENDER_PREFIX + (dom ?: sender?.trim()?.lowercase()?.replace(SPACES, " ")?.take(40)?.ifEmpty { null } ?: "unknown")

        // 1. Order confirmation (checked first: order mails also say "paid", "UPI", "card").
        if (ORDER_WORDS.containsMatchIn(full)) {
            val hint = dom ?: sender?.trim()
            val withShop = if (hint.isNullOrEmpty()) full else "$full · $hint"
            OrderParser.parse(withShop, timestamp)?.let { return it.copy(raw = full.take(2000)) }
        }
        if (IGNORE_SUBJECT.containsMatchIn(subj)) return null

        // 2. Bank alert: the SMS templates fit alert emails once the footer is gone.
        val text = essentials(body)
        for (candidate in listOf(text, subj)) {
            if (candidate.isEmpty() || !BANK_EVIDENCE.containsMatchIn(candidate)) continue
            val r = (SmsParser.parse(PARSE_SENDER, candidate, timestamp) as? SmsParser.Result.Parsed)?.record ?: continue
            return r.copy(
                source = Source.NOTIFICATION,
                sender = senderKey,
                rawHash = rawHashOf(Source.NOTIFICATION, senderKey, 0, "$subj|$raw"),
                raw = full.take(1000),
                ref = r.ref ?: LONG_REF.find(full)?.groupValues?.get(1),
            )
        }
        return null
    }
}
