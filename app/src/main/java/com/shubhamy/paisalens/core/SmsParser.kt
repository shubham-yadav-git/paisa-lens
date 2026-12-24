package com.shubhamy.paisalens.core

/**
 * Turns bank / UPI / card alert SMS into [ParsedRecord]s.
 *
 * Privacy rule: only messages from alphanumeric business sender IDs (e.g. "AD-HDFCBK")
 * are ever looked at. Messages from personal phone numbers are ignored outright, so
 * a friend's chat that mentions "Rs 500" is never read or stored.
 */
object SmsParser {

    sealed interface Result {
        data class Parsed(val record: ParsedRecord) : Result
        /** Looked financial (from a bank-like sender with an amount) but no template matched. */
        data class Unparsed(val reason: String) : Result
        /** Not a transaction: OTP, promo, personal SMS, reminders. Never stored. */
        data object Ignored : Result
    }

    private val I = RegexOption.IGNORE_CASE

    /** Business sender IDs: "AD-HDFCBK", "VM-SBIUPI-S", "HDFCBK", "JX-ICICIT". */
    private val BUSINESS_SENDER = Regex("""^(?:[A-Z]{2}-)?[A-Z0-9]{5,9}(?:-[A-Z])?$""", I)

    private val IGNORE_PATTERNS = listOf(
        Regex("""\botp\b|one[ -]time password|verification code|\bcode is\b""", I),
        Regex("""has requested (?:money|rs|inr|₹)|collect request|requesting (?:rs|inr|₹)""", I),
        Regex("""will be debited|is due|due on|due date|will be (?:auto[- ]?)?debited|scheduled|mandate|e-?mandate|reminder|overdue""", I),
        Regex("""pre-?approved|loan (?:of|up ?to)|apply now|win (?:rs|inr|₹|up)|offer|limit (?:increased|enhanced)|bit\.ly|congratulations""", I),
    )

    private val DEBIT_WORDS = Regex("""\b(debited|debit|spent|sent|paid|withdrawn|purchase|deducted|transferred|dr)\b""", I)
    private val CREDIT_WORDS = Regex("""\b(credited|credit alert|received|deposited|refund(?:ed)?|reversed|reversal|cr)\b""", I)

    private const val NUM = """(\d{1,3}(?:,\d{2,3})+(?:\.\d{1,2})?|\d+(?:\.\d{1,2})?)"""
    private val VERB_AMOUNT = Regex("""(?:debited|credited|spent|withdrawn|sent|paid)\s+(?:by|for|with|of)?\s*$NUM""", I)
    private val BALANCE = Regex("""(?:avl|avbl|available|aval|clr|clear|total)?\.?\s*bal(?:ance)?\.?\s*(?:is|:|-)?\s*(?:rs\.?|inr|₹)?\s*:?\s*$NUM""", I)

    private val REF_PATTERNS = listOf(
        Regex("""upi\s*ref(?:erence)?\.?\s*(?:no\.?|number)?\s*[:\-]?\s*(\d{9,})""", I),
        Regex("""\bUPI[/:]\s*P2[AM]/(\d{9,})""", I),
        Regex("""\bUPI[/:]\s*(\d{12})\b""", I),
        Regex("""\(UPI\s*(?:ref)?\s*[:\-]?\s*(\d{9,})\)""", I),
        Regex("""\b(?:rrn|utr)\s*(?:no\.?)?\s*[:\-]?\s*([A-Z0-9]{9,})""", I),
        Regex("""\bref(?:\.|erence)?\s*(?:no\.?|num(?:ber)?|id)?\s*[:\-]?\s*(\d{6,})""", I),
        Regex("""\btxn\s*(?:id|no\.?)\s*[:\-]?\s*([A-Z0-9]{8,})""", I),
    )

    private val ACCOUNT_PATTERNS = listOf(
        Regex("""\bcard\s*(?:no\.?)?\s*(?:ending|ending with|ending in)?\s*[:\-]?\s*[x*]*\s*(\d{4})\b""", I),
        Regex("""\b(?:a/c|acct|account|ac)\.?\s*(?:no\.?)?\s*[:\-]?\s*[x*.]*\s*(\d{3,6})\b""", I),
    )

    private val COUNTERPARTY_PATTERNS = listOf(
        Regex("""\bUPI[/:]\s*P2[AM]/\d+/([A-Za-z0-9 &.@_\-]+?)(?:\s+(?:not you|on|ref)|[/.,]|$)""", I),
        Regex("""\b(?:to|from|by)\s+VPA\s+([\w.\-]+@[A-Za-z]+)""", I),
        Regex("""\btrf to\s+([A-Za-z0-9 &.\-]+?)(?:\s+(?:ref\w*|on|upi)\b|[.,]|$)""", I),
        Regex(""";\s*([A-Za-z0-9 &.\-]+?)\s+credited""", I),
        Regex("""\bTo\s+([A-Za-z0-9 &.\-]+?)\s+On\b""", I),
        Regex("""\bat\s+([A-Za-z0-9 &.*_\-]+?)(?:\s+(?:on|via|ref|txn|for)\b|[.,]|$)""", I),
        Regex("""\b(?:from|by)\s+([A-Za-z0-9 &.\-]+?)(?:\s+(?:on|ref|via|upi)\b|[.(,]|$)""", I),
        Regex("""\b([\w.\-]+@[A-Za-z]+)\b(?!\.)""", I),
    )

    fun isBusinessSender(sender: String): Boolean {
        val s = sender.trim()
        if (s.startsWith("+") || s.all { it.isDigit() }) return false
        return BUSINESS_SENDER.matches(s)
    }

    fun parse(sender: String, body: String, timestamp: Long): Result {
        if (!isBusinessSender(sender)) return Result.Ignored
        val text = body.replace(Regex("""\s+"""), " ").trim()
        if (IGNORE_PATTERNS.any { it.containsMatchIn(text) }) return Result.Ignored

        val balanceMatch = BALANCE.find(text)
        val amount = firstAmountOutside(text, balanceMatch?.range) ?: run {
            return if (DEBIT_WORDS.containsMatchIn(text) || CREDIT_WORDS.containsMatchIn(text))
                Result.Unparsed("no amount") else Result.Ignored
        }
        if (amount <= 0) return Result.Ignored

        val debitAt = DEBIT_WORDS.find(text)?.range?.first ?: Int.MAX_VALUE
        val creditAt = CREDIT_WORDS.find(text)?.range?.first ?: Int.MAX_VALUE
        val lower = text.lowercase()
        val failedWords = Regex("""failed|declined|unsuccessful|could not be processed""").containsMatchIn(lower)
        if (debitAt == Int.MAX_VALUE && creditAt == Int.MAX_VALUE && !failedWords) {
            // Balance-only messages ("Avl bal in A/c XX12 is Rs 5,000") have no movement.
            return if (Regex("""\bbal(?:ance)?\b""").containsMatchIn(lower)) Result.Ignored else Result.Unparsed("no direction")
        }
        // A failed attempt with no verb ("UPI transaction of Rs 300 has failed") was an outgoing payment.
        var direction = if (debitAt <= creditAt) Direction.DEBIT else Direction.CREDIT

        val kind = when {
            Regex("""failed|declined|unsuccessful|could not be processed""").containsMatchIn(lower) &&
                !lower.contains("revers") && !lower.contains("refund") -> Kind.FAILED
            lower.contains("revers") -> Kind.REVERSAL
            lower.contains("refund") -> Kind.REFUND
            lower.contains("cashback") && direction == Direction.CREDIT -> Kind.CASHBACK
            Regex("""payment (?:of .{0,25})?(?:has been )?received.{0,40}credit card|credit card.{0,60}payment.{0,20}received|thank you for (?:the )?payment""").containsMatchIn(lower) -> Kind.BILL_PAYMENT
            Regex("""\batm\b|cash withdraw|withdrawn""").containsMatchIn(lower) -> Kind.CASH_WITHDRAWAL
            Regex("""added to (?:your )?(?:\w+ )?wallet|wallet (?:top ?up|load)|add money""").containsMatchIn(lower) -> Kind.WALLET_TOPUP
            else -> Kind.PAYMENT
        }
        if (kind == Kind.REVERSAL || kind == Kind.REFUND || kind == Kind.BILL_PAYMENT && !lower.contains("debited")) {
            direction = Direction.CREDIT
        }

        val channel = when {
            lower.contains("upi") || Regex("""[\w.\-]+@[a-z]+\b""").containsMatchIn(lower) -> Channel.UPI
            lower.contains("card") -> Channel.CARD
            kind == Kind.CASH_WITHDRAWAL -> Channel.ATM
            Regex("""\b(neft|imps|rtgs|net ?banking)\b""").containsMatchIn(lower) -> Channel.NETBANKING
            lower.contains("wallet") -> Channel.WALLET
            else -> Channel.OTHER
        }

        val counterparty = findCounterparty(text)
        val billByName = counterparty != null && Regex("""\bcred\b|cc ?bill|credit ?card|cardbill""", I).containsMatchIn(counterparty)
        val finalKind = if (kind == Kind.PAYMENT && direction == Direction.DEBIT && billByName) Kind.BILL_PAYMENT else kind

        return Result.Parsed(
            ParsedRecord(
                source = Source.SMS,
                sender = sender.trim().uppercase(),
                timestamp = timestamp,
                amountPaise = amount,
                direction = direction,
                kind = finalKind,
                channel = channel,
                ref = REF_PATTERNS.firstNotNullOfOrNull { it.find(text)?.groupValues?.get(1) }?.uppercase(),
                accountLast4 = ACCOUNT_PATTERNS.firstNotNullOfOrNull { it.find(text)?.groupValues?.get(1) }?.takeLast(4),
                counterparty = counterparty,
                balancePaise = balanceMatch?.groupValues?.get(1)?.let(Amounts::toPaise),
                rawHash = rawHashOf(Source.SMS, sender.trim().uppercase(), timestamp, body),
                raw = body,
            )
        )
    }

    private fun firstAmountOutside(text: String, exclude: IntRange?): Long? {
        fun ok(r: IntRange) = exclude == null || r.first !in exclude
        Amounts.CURRENCY_AMOUNT.findAll(text).firstOrNull { ok(it.range) }?.let { return Amounts.toPaise(it.groupValues[1]) }
        VERB_AMOUNT.findAll(text).firstOrNull { ok(it.range) }?.let { return Amounts.toPaise(it.groupValues[1]) }
        Amounts.AMOUNT_THEN_CURRENCY.findAll(text).firstOrNull { ok(it.range) }?.let { return Amounts.toPaise(it.groupValues[1]) }
        return null
    }

    private val NOT_A_NAME = Regex("""^(?:your|you|a/?c|acct|account|card|bank|upi|the|ur|rs\.?|inr|vpa|atm|imps|neft|rtgs|nach|ecs|net ?banking|mobile ?banking|\d+.*)$""", I)

    internal fun findCounterparty(text: String): String? {
        for (p in COUNTERPARTY_PATTERNS) {
            for (m in p.findAll(text)) {
                val v = m.groupValues[1].trim().trim('.', ',', '-', ' ')
                if (v.length < 2 || v.length > 40) continue
                if (NOT_A_NAME.matches(v)) continue
                if (Regex("""\b(?:a/c|acct|account|card)\b""", I).containsMatchIn(v)) continue
                return v
            }
        }
        return null
    }
}
