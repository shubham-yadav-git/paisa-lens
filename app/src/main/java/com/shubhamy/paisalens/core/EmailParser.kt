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
    /** How much of "subject · body" a bank record keeps in `raw`. */
    private const val RAW_CHARS = 1000
    /** Passes the SMS parser's business-sender check; the text must still look like a bank alert. */
    private const val PARSE_SENDER = "EMAILX"
    private val I = RegexOption.IGNORE_CASE

    private val IGNORE_SUBJECT = Regex("""\boffers?\b|\bsale\b|\bdeals?\b|cashback up to|pre-?approved|eligible|apply now|\bwin\b|statement|\bdue\b|reminder|password|(?<!without )\botp\b|verification|newsletter|webinar""", I)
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

        // 2. Bank alert: the SMS templates fit alert emails once the footer is gone. A safety note run
        // into the payment's own sentence ("… UPI If this was not you, call us") is cut off rather than losing both.
        // A mail app's text starts with the subject again. "… on your Credit Card without OTP" (the only OTP
        // subject that gets this far) would then read as a one-time password, so that repeat is left out.
        val said = if (OTP.containsMatchIn(subj) && clean(body.trim().substringBefore('\n')) == subj) body.trim().substringAfter('\n', "") else body
        val text = essentials(said)
        for (candidate in listOf(text, subj, untilWords(SAFETY_NOTE, said))) {
            if (candidate.isEmpty() || !BANK_EVIDENCE.containsMatchIn(candidate)) continue
            val r = read(candidate, timestamp) ?: continue
            // The templates found no payee: the email-only layouts, on the text the record keeps (so the repair reads the same).
            val kept = full.take(RAW_CHARS)
            val name = payee(kept, senderKey, r.amountPaise, r.direction)
                ?: PayeeName.visible(PayeeName.of(r.counterparty, senderKey), kept)?.takeUnless { isHalved(it, kept) }
            val billByName = name != null && r.kind == Kind.PAYMENT && r.direction == Direction.DEBIT && SmsParser.isCardBillName(name)
            return r.copy(
                counterparty = name,
                kind = if (billByName) Kind.BILL_PAYMENT else r.kind,
                source = Source.NOTIFICATION,
                sender = senderKey,
                rawHash = rawHashOf(Source.NOTIFICATION, senderKey, 0, "$subj|$raw"),
                raw = full.take(RAW_CHARS),
                ref = r.ref ?: LONG_REF.find(full)?.groupValues?.get(1),
            )
        }
        return null
    }

    // ---- alerts the SMS templates can't read (mirror in EmailParser.swift) ----

    private val SAFETY_NOTE = Regex("""never share|do not share|don'?t share|call (?:us|our)|customer care|helpline|toll[- ]free|if (?:you|this)\b.{0,30}\bnot\b|report (?:it|this)|block your""", I)
    /**
     * Card and payment alerts that never say "debited". The amount is part of each phrase, so a limit,
     * reward or "if you have not …" line can't pass.
     */
    private val DEBIT_HINT = Regex(listOf(
        """\busing\b.{0,80}?card\b.{0,40}?\bfor (?:a transaction of )?$AMT at\b""",
        """card\b.{0,60}?\b(?:has been|was) used for (?:a )?(?:transaction|payment|purchase) of $AMT""",
        """card\b.{0,60}?\bused to make a payment\b.{0,20}?\bamount\s*:\s*$AMT""",
        """(?<!\bif )\byou(?:'ve| have)(?: successfully)? made (?:a|an) (?:online )?(?:(?:neft|imps|rtgs|upi) )?payment of $AMT (?:towards|to|at)\b""",
        """\btransaction amount\s*:\s*$AMT.{0,20}?\bmerchant name\b""",
        """\btransaction of $AMT at (?!any\b|our\b|all\b).{2,60}?\b(?:was successful|is successful|is approved)\b""",
        """\btransaction on your\b.{0,60}?\bcard\b.{0,40}?\bfor $AMT.{0,80}?\bis approved\b""",
    ).joinToString("|"), I)
    private val OTP = Regex("""\botp\b""", I)
    /** "Your beneficiary X has received …" is money going out. */
    private val BENEFICIARY_GOT = Regex("""\byour beneficiary\b.{0,60}\bhas received\b""", I)

    private fun untilWords(words: Regex, text: String): String =
        SENTENCE_BREAK.split(text).map { s -> clean(words.find(s)?.let { s.substring(0, it.range.first) } ?: s) }
            .filter { it.isNotEmpty() }.joinToString(" ").take(MAX_CHARS)

    private fun read(text: String, timestamp: Long): ParsedRecord? {
        var result = SmsParser.parse(PARSE_SENDER, text, timestamp)
        if (result !is SmsParser.Result.Parsed && DEBIT_HINT.containsMatchIn(text))
            result = SmsParser.parse(PARSE_SENDER, "$text · debited", timestamp)
        val r = (result as? SmsParser.Result.Parsed)?.record ?: return null
        return if (BENEFICIARY_GOT.containsMatchIn(text)) r.copy(direction = Direction.DEBIT) else r
    }

    // ---- the payee (mirror in EmailParser.swift) ----

    private const val AMT = """(?:₹|rs\.?|inr)\s*[0-9][0-9,]*(?:\.[0-9]{1,2})?"""
    /** Where the next labelled row begins: stored mail has no line breaks. */
    private const val NEXT_LABEL = """\s+(?:(?:amount|amt)\*?\s*(?:[:\-]|rs\b|inr\b|₹|[0-9])|date\s*(?:[:\-]|[0-9]|(?:(?:and|&)\s*)?time)|(?:time|mode|status|remarks?|currency|category|vpa|ifsc|type|account|a/c|balance)\s*[:\-]|(?:transaction|txn|payment|upi|bank|card|sender|beneficiary|payee|remitter)\s+(?:id\b|no\b|number|ref|date|time|amount|type|mode|status|transaction|ending|name|account|a/c|bank|ifsc|vpa|mobile)|(?:ref|reference|utr|rrn|umrn)\s*(?:no\b|number|id\b|[:\-]|[0-9])|(?:avl|available)\s+(?:bal|limit|lmt)|[a-z]+ bank (?:credit|debit) card|on\s+[0-9]|if\s+(?:you|not|this)|not you|(?:warm |best |kind )?regards|thank you)"""
    /** A full stop, but not the one in "Mr." or "St.". */
    private const val DOT = """(?:\.\.|(?<!\b(?:mr|mrs|ms|dr|st|sri|smt|prof))\.(?:\s|$))"""
    private const val PHRASE_END = """\s*(?:[·|,;(!?]|$DOT|$))"""
    private const val END = """(?=\s*(?:[·|,;(\[!?]|$DOT|$)|$NEXT_LABEL)"""
    private const val LABEL_SEP = """\s*(?::|\s[\-–]\s)\s*(?:vpa\s+)?"""
    private const val NAME = """(.{2,60}?)"""
    private const val VPA = """[\w.\-]+@[a-z][a-z0-9]+"""
    /** The name a bank prints beside a UPI ID: "x@ybl (NAME)", "x@ybl NAME on 05-05-26". */
    private val BESIDE_VPA = listOf(
        Regex("""\b$VPA\s*\($NAME(?:\)|\.\.\.)""", I),
        Regex("""(?<=\bvpa )$VPA\s+((?-i:[A-Z])[A-Za-z .'&]{1,38}?)(?=\s+on\s+[0-9])""", I),
    )
    /** "RTGS:<ref>/Mr ASHOK", "N/<ref>/<ifsc>/NAVEEN". */
    private val RAIL_NARRATION = Regex("""\b(?:neft|imps|rtgs|n)\s*[:/\-]\s*(?:[A-Z]*[0-9][A-Z0-9]{6,}/)+([^/.]{2,40}?)(?=[/.]|$)""", I)
    /** Words that follow a UPI ID without being its owner. */
    private val NOT_BESIDE = Regex("""^(?:dated|date|avl|available|bal|ref|utr|rrn|on|upi|info|not|successful|and|of|is)\b|\bbal\b""", I)
    /** The text just before a UPI ID that is the user's own side of the payment. */
    private val OWN_ON_DEBIT = Regex("""\b(?:from|your)\s+(?:vpa\s*:?\s*)?$""", I)
    private val OWN_ON_CREDIT = Regex("""\b(?:your|to)\s+(?:vpa\s*:?\s*)?$""", I)
    private val DEBIT_LAYOUTS = listOf(
        Regex("""\b(?:merchant(?:\s+name)?|beneficiary(?:\s+name)?|payee(?:\s+name)?|paid\s+to|transferred\s+to)$LABEL_SEP$NAME$END""", I),
        Regex("""\b(?:merchant|terminal owner)\s+name\s+(?:vpa\s+)?(.{2,40}?)(?=$NEXT_LABEL)""", I),
        Regex("""$AMT\s+(?:(?:has been|was|is)\s+)?(?:successfully\s+)?(?:paid|sent|transferred)\s+(?:successfully\s+)?to\s+(?:vpa\s+)?$NAME(?=\s+(?:via|using|through|from|on|successfully|towards|for)\b|$PHRASE_END""", I),
        Regex("""\b(?:paid|sent|transferred|payment of)\s+$AMT\s+(?:successfully\s+)?to\s+(?:vpa\s+)?$NAME(?=\s+(?:via|using|through|from|on|successfully|towards|for|is|was|has)\b|$PHRASE_END""", I),
        Regex("""\b(?:neft|imps|rtgs)\b.{0,60}?\bpaid\s+to\s+$NAME(?=$PHRASE_END""", I),
        Regex("""\byour beneficiary\s+$NAME(?=\s+has received\b)""", I),
        Regex("""\bcredited\s+to\s+(?!vpa\b)$NAME(?=\s*\(\s*upi\b)""", I),
        Regex("""\b(?:ecom pur|pos)/([^/]{2,40})/""", I),
        RAIL_NARRATION,
        Regex("""\btowards\s+$NAME(?=\s+(?:through|via|from|on)\b|$PHRASE_END""", I),
        Regex("""\bat\s+(.{2,40}?)(?=\s+on\s+[0-9])""", I),
    )
    private val CREDIT_LAYOUTS = listOf(
        RAIL_NARRATION,
        Regex("""\b(?:remitter(?:\s+name)?|sender(?:\s+name)?|payer(?:\s+name)?|sent\s+by|received\s+from|from\s+merchant)$LABEL_SEP$NAME$END""", I),
        Regex("""\breceived\s+$AMT\s+from\s+(?:vpa\s+)?$NAME(?=\s+(?:via|using|through|on|in|successfully)\b|$PHRASE_END""", I),
    )
    private val BARE_VPA = Regex("""\bvpa\s*:?\s*($VPA)\b""", I)
    private val APOSTROPHES = listOf("&#39;", "&#039;", "&apos;", "&#8217;", "&rsquo;", "’")

    /** The stored text was cut in the middle of this name. */
    private fun isHalved(name: String, raw: String) = raw.length >= RAW_CHARS && raw.trimEnd(' ', '.').endsWith(name)

    /**
     * The payee in a bank email as stored ("subject · body", cut at [RAW_CHARS]) for a payment already
     * read as [amountPaise] [direction]. Live parsing and the repair of saved rows both use it. The SMS
     * templates come first; a UPI ID is replaced by the name printed with it, when there is one.
     */
    fun payee(raw: String, sender: String, amountPaise: Long, direction: Direction): String? {
        // "…" written as dots ends a name for the templates and layouts.
        val written = APOSTROPHES.fold(raw.replace("&amp;", "&").replace("&nbsp;", " ").replace("…", "...")) { t, a -> t.replace(a, "'") }
        // As in [parse]: "subject · subject …" with an OTP subject is read from after both.
        val subject = written.substringBefore(" · ", "")
        val after = written.substringAfter(" · ")
        val text = if (OTP.containsMatchIn(subject) && after.startsWith(subject)) after.removePrefix(subject).trim() else written
        fun usable(name: String?): String? = PayeeName.visible(PayeeName.of(name, sender), raw)?.takeUnless { isHalved(it, raw) }
        fun template(t: String): String? {
            val r = read(t, 0) ?: return null
            return if (r.amountPaise == amountPaise && r.direction == direction) usable(r.counterparty) else null
        }
        val found = template(essentials(text)) ?: template(untilWords(SAFETY_NOTE, text))
        if (found != null && '@' !in found) return found
        // Footer words end a sentence's useful part ("Never share…", "Offers…").
        val kept = untilWords(NOISE_SENTENCE, text)
        val own = if (direction == Direction.DEBIT) OWN_ON_DEBIT else OWN_ON_CREDIT
        for (p in BESIDE_VPA)
            for (m in p.findAll(kept)) {
                if (NOT_BESIDE.containsMatchIn(m.groupValues[1]) || own.containsMatchIn(kept.substring(maxOf(0, m.range.first - 20), m.range.first))) continue
                usable(m.groupValues[1])?.takeIf { '@' !in it }?.let { return it }
            }
        for (p in if (direction == Direction.DEBIT) DEBIT_LAYOUTS else CREDIT_LAYOUTS)
            for (m in p.findAll(kept)) usable(m.groupValues[1])?.takeIf { '@' !in it }?.let { return it }
        return found ?: BARE_VPA.find(kept)?.let { usable(it.groupValues[1]) }
    }
}
