package com.shubhamy.paisalens.core

/**
 * The check a payee name read from a notification (bank email or UPI app) must pass. Names feed
 * duplicate matching, category overrides and own-transfer detection, so no name beats a wrong one.
 */
object PayeeName {
    /** Bump when the name rules change: saved notification records without a name are read once more. */
    const val VERSION = 1

    private val I = RegexOption.IGNORE_CASE
    private val VPA = Regex("""^[\w.\-]{2,}@[A-Za-z][A-Za-z0-9]+$""")
    private val PRONOUN = Regex("""^(?:(?:you|us|me|it|a|an|the|sir|madam|sir/madam)$|you\s+(?:have|are|can|will|may|and)\b|(?:your|ur|our|dear|customer|any|this|that|his|her|their)\b|the\s+(?:bank|account|customer|merchant|beneficiary|above|following|same)\b)""", I)
    /** Words banks print where a name would go. */
    private val PLACEHOLDER = Regex("""^(?:n\.?/?a\.?|nil|none|null|self|support|pos|an? atm|e-?com(?:merce)?|online(?: (?:purchase|payment|transaction|transfer))?|not (?:available|applicable)|upi(?: id\b.*)?|app|bank|scammers?)$|alerts$|^atms?\b|^(?:emi|charges|fees?)\b|^(?:upi id|amount|reversal|refund|nach|ecs)\b|\b(?:monday|tuesday|wednesday|thursday|friday|saturday|sunday)\b.*\bto\b""", I)
    /** "NEFT-CITIN260000001-ACME", "upi-kumar juice centre": the rail and its reference before the name. */
    private val RAIL_PREFIX = Regex("""^(?:(?:neft|imps|rtgs)(?:\s*cr)?[-/:]\s*(?:[A-Z]*\d[A-Z0-9]{7,}[-/])?|upi(?:-| from ))""", I)
    /** Phrases of the message itself. Single words ("Money", "Balance") stay: shops use them. */
    private val PROSE = Regex("""\b(?:a/c|acct|account|transaction|txn|customer care|helpline|net ?banking|mobile ?banking|otp|e-?mail|click here|website)\b|\b(?:available|avl|closing|wallet) bal(?:ance)?\b|\b(?:money|payment) (?:received|successful|sent)\b|^(?:balance|money|payment|received|successful|merchant|beneficiary|payee|sms|registered)$|[x*]{2,}\s*\d|https?:|www\.|…|\.\.|:""", I)
    /** Amounts, dates, times and bare numbers ("24 Seven" is still a name). */
    private val NUMBER = Regex("""^(?:(?:rs\.?|inr)(?![a-z])|₹|\d+(?:[-/.,:]\d+)+|\d+$|\d{1,2}[ \-]?(?:jan|feb|mar|apr|may|jun|jul|aug|sep|oct|nov|dec)\b)""", I)
    private val BANK_FILLER = Regex("""\b(?:bank|ltd|limited|credit|debit|card|net ?banking|upi|imps|neft|rtgs)\b""", I)
    /** In [Banks.known], but also people's payees. */
    private val PAYEES = setOf("paytm", "amazon pay", "phonepe", "bajaj finance")

    /** [raw] shows [name] running into the "…" of a shortened notification: there may be more of it. */
    fun isShortened(name: String, raw: String): Boolean =
        Regex(Regex.escape(name) + """\s*(?:…|\.\.\.)""", I).containsMatchIn(raw.replace('’', '\''))

    /** A shortened name is kept as far as it shows, unless that is under 3 letters. */
    fun visible(name: String?, raw: String): String? = name?.takeUnless { it.count(Char::isLetter) < 3 && isShortened(it, raw) }

    /** [name] tidied, or null when it isn't a payee: a bank, the [sender] itself, a number or a piece of the message's prose. */
    fun of(name: String?, sender: String? = null): String? {
        val n = name?.replace('’', '\'')?.replace(Regex("""\s+"""), " ")?.trim()?.trim('.', ',', '-', ';', '!', '\'', '"', ' ')?.trimEnd('*')?.replace(RAIL_PREFIX, "") ?: return null
        if (n.length < 2 || n.length > 40) return null
        if (VPA.matches(n)) return n
        if ('@' in n || n.count(Char::isLetter) < 2) return null
        if (PLACEHOLDER.containsMatchIn(n) || PRONOUN.containsMatchIn(n) || PROSE.containsMatchIn(n) || NUMBER.containsMatchIn(n)) return null
        // "HDFC Bank Credit Card" is who a card bill is paid to.
        if (!SmsParser.isCardBillName(n) && n.lowercase().removeSuffix(" ltd").removeSuffix(" limited") !in PAYEES && BANK_FILLER.replace(Banks.removeNames(n), " ").none(Char::isLetter)) return null
        if (sender != null) {
            fun key(s: String) = s.lowercase().filter(Char::isLetterOrDigit)
            val s = sender.removePrefix(EmailParser.SENDER_PREFIX)
            val own = NotificationParser.APPS[s] ?: if ('.' in s && ' ' !in s) s.split('.').let { it.getOrElse(it.size - 2) { s } } else s
            if (key(n) == key(own)) return null
        }
        return n
    }
}
