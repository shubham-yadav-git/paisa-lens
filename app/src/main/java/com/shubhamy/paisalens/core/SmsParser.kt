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

    /** Raised when messages that used to be dropped can now be read: past SMS are then read once more. */
    const val VERSION = 1

    /** No money moved, whatever else the message says: requests, counters, statements, EMI conversions, SIP and mandate set-up. */
    private val NEVER_A_PAYMENT = listOf(
        Regex("""has requested (?:money|rs|inr|₹)|collect request|requesting (?:rs|inr|₹)""", I),
        Regex("""\bur \d+(?:st|nd|rd|th) upi txn|statement .{0,40}(?:sent|generated)|total (?:amount )?due|minimum (?:amount )?due|converted (?:in)?to emi|sip (?:request )?(?:is |has been )?registered|autopay .{0,40}(?:created|set ?up|registered)|mandate .{0,20}(?:created|registered)""", I),
    )
    private val COMING_UP = Regex("""will be debited|is due|due on|due date|will be (?:auto[- ]?)?debited|scheduled|mandate|e-?mandate|reminder|overdue""", I)
    private val PROMO = Regex("""pre-?approved|loan (?:of|up ?to)|apply now|play now|win (?:rs|inr|₹|up)|you(?:'ve| have) won|claim (?:now|your)|offer|limit (?:has been )?(?:increased|enhanced)|bit\.ly|congratulations""", I)

    /** "USD 11.80 spent" – the only INR figure in these is the card limit, so there's no INR amount to record. */
    private val FOREIGN_AMOUNT = Regex("""\b(?:USD|EUR|GBP|AED|SGD|AUD|CAD|JPY|CHF|THB|MYR|HKD|SAR|QAR|NZD|CNY|LKR|NPR|TRY|ZAR|IDR|VND|KRW|PHP|TWD|SEK|NOK|DKK|PLN|CZK|HUF|OMR|KWD|BHD|EGP|KES|MUR|MVR|BDT|BTN|ILS|BRL|MXN)\s?\d""")
    /** Card limits are not balances and never the transaction amount. */
    private val LIMIT = Regex("""(?:avl|avbl|available|aval)\.?\s*(?:(?:credit|cr)\s*)?(?:lmt|limit)\s*(?:is)?\s*[:\-]?\s*(?:rs\.?|inr|₹)?\s*[:.]?\s*$NUM""", I)

    private val DEBIT_WORDS = Regex("""\b(debited|debit|spent|sent|paid|withdrawn|purchase|deducted|transferred|dr|used (?:for|at)|inb txn|sip txn successful)\b""", I)
    private val CREDIT_WORDS = Regex("""\b(credited|credit alert|received|deposited|refund(?:ed)?|reversed|reversal|cr|loaded with|has credit for)\b""", I)
    /** "RAHUL has sent Rs.500 to your A/c": a debit verb that means money came in. */
    private val SENT_TO_YOU = Regex("""\b(?:sent|transferred|paid)\s+(?:rs\.?|inr|₹)?\s*[:.]?\s*[\d,]+(?:\.\d+)?\s+to your\b""", I)

    private const val MAX_CHARS = 5000
    private const val NUM = """(\d{1,3}(?:,\d{2,3})+(?:\.\d{1,2})?|\d+(?:\.\d{1,2})?)"""
    private val VERB_AMOUNT = Regex("""(?:debited|credited|spent|withdrawn|sent|paid)\s+(?:by|for|with|of)?\s*$NUM""", I)
    private val BALANCE = Regex("""(?:avl|avbl|available|aval|clr|clear|total)?\.?\s*bal(?:ance)?\.?\s*(?:(?:in|of|for)\s+(?:your\s+)?(?:a/c|acct|account|ac)\b\.?\s*(?:no\.?\s*)?[x*.\d]*\s*)?(?:as (?:of|on)\s+[^\s:]+\s*)?(?:is|:|-)?\s*(?:rs\.?|inr|₹)?\s*:?\s*$NUM""", I)

    // ---- did money move? ----

    private const val MONEY = """(?:rs\.?|inr|₹)\s*[:.]?\s*$NUM"""
    private const val DONE = """(?:debited|credited|spent|withdrawn|deducted|sent|paid|transferred|received|deposited)"""
    /**
     * An amount and a finished verb side by side ("Rs 500 debited", "debited with Rs 500"). "Will be", "to be"
     * and "can now be" don't fit, nor does "get Rs 500 credited". With an account or card number this is a
     * payment, whatever the footer goes on to say about OTPs, offers or due dates.
     */
    private val MOVED = Regex("""(?<!\b(?:get|win|won|earn|avail|want|need|up ?to|of up to) )$MONEY\s+(?:(?:has been|have been|is|was)\s+)?(?:successfully\s+)?$DONE\b|(?<!\bbe )(?<!\bnot )(?<!\bget )\b$DONE\s+(?:by|for|with|of)?\s*$MONEY""", I)
    private const val OTP_WORDS = """\b(?:otp(?:is)?\d*|o\.t\.p|one[- ]time (?:password|pin|code|passcode)|(?:verification|secret|security|login|auth|authentication) code|passcode)\b"""
    private val OTP = Regex(OTP_WORDS, I)
    /** A code beside "OTP", or opening a message that mentions one. */
    private val OTP_CODE = Regex("""$OTP_WORDS[^.!?]{0,25}?\b\d{3,4}[- ]?\d{1,4}\b|^\W*(?:dear \w+\W+)?\d{3,4}-?\d{1,4}\b|(?<![\w*])\d{3,4}-?\d{1,4} is (?:the|your|ur)\b""", I)
    /** A code to type in, whether or not the message says "OTP". */
    private val CODE_TO_ENTER = Regex("""\b(?:enter|use) \d{3,4}-?\d{1,4}\b|(?<!\b(?:pin|branch|ifsc|sort|area) )\bcode is:? ?\d{4,8}\b|(?<![\w*])\d{4,8} is (?:the|your|ur) (?:\w+ )?code\b""", I)
    /** The only ways a payment's own message may say "OTP". */
    private val OTP_ADVICE = Regex("""\b(?:never|do not|don'?t|not)\s+(?:\w+\s+){0,2}?(?:share|disclose|reveal|asks?|calls?)\b[^.!?;]{0,80}|\botp(?:\s*/\s*\w+){0,3} (?:should|must|is|are|will) (?:not|never)\b[^.!?;]{0,40}|\bbeware of[^.!?;]{0,40}|\bwithout (?:an? )?otp\b""", I)
    /** Parts that say what might happen or what not to do. They are blanked before the verbs are read. */
    private val NOT_SAID = listOf(
        Regex("""\b(?:will|shall|would|can|could|may|to)(?: \w+)? be (?:\w+[ -])?(?:credited|debited|reversed|refunded|deducted|paid|received|transferred|deposited|spent|sent|withdrawn|used)(?: back)?\b""", I),
        Regex("""\bif\b(?:rs\.|\.(?=\d)|[^.!?;]){0,80}""", I),
        Regex("""\bnot (?:been |yet |yet been )?(?:debited|credited|deducted|received)\b""", I),
        Regex("""\b(?:never|do not|don'?t)\s+(?:share|disclose|reveal)[^.!?;]{0,80}""", I),
        Regex("""\bget (?:it|this|them) credited\b""", I),
        Regex("""\bdear dr\b""", I),
    )
    private val FAILED = Regex("""failed|declined|unsuccessful|could not be processed""", I)
    private val BOUNCED = Regex("""returned (?:unpaid|due to|for)|insufficient (?:funds|balance)|dishonou?red|bounced""", I)
    /** The bank's fee for a bounce is a real debit. */
    private val CHARGES = Regex("""\b(?:charges?|penalty|fees?)\b""", I)
    private val DATE = Regex("""\b\d{1,2}[-/ ](?:\d{1,2}|[a-z]{3})[-/ ]\d{2,4}\b""", I)
    /** A biller or shop confirming it got the user's payment. */
    private val RECEIPT = Regex("""\breceived (?:your |the )?(?:payment|premium)\b|\b(?:payment|premium|fees?)\b.{0,30}\breceived\b|\brecharge\b.{0,30}\bsuccess""", I)
    private val REFUND_STARTED = Regex("""\brefund\b.{0,80}\b(?:initiated|on its way)\b""", I)
    /** "Valid till 31-12-26" dates the offer, not a payment. */
    private val OFFER_ENDS = Regex("""\b(?:valid|till|until|before|by|expir\w+|ends?)\b\W+(?:\w+\W+){0,2}?\d{1,2}[-/ ](?:\d{1,2}|[a-z]{3})[-/ ]\d{2,4}\b|\bin \d+ (?:minutes?|mins?|hours?|seconds?)\b""", I)
    private val PAID_OUT = Regex("""\b(?:debited|spent|withdrawn|deducted|sent|paid|transferred)\b""", I)
    private val BIG_UNIT = Regex("""^\s*(?:lakhs?|lacs?|crores?)\b""", I)

    /** The user's own account or card, in more layouts than [ACCOUNT_PATTERNS] takes a number from. */
    private val NAMES_ACCOUNT = Regex("""\b(?:a/c|acct|account)\s*(?:no\.?\s*)?(?:ending (?:in |with )?)?\(?(?:[x*]+\d{2,6}|\d{3,6})\b""", I)
    private val DEBIT_CARD = Regex("""\bdebit card\b""", I)

    private fun blank(text: String, parts: List<Regex>) = parts.fold(text) { t, p -> p.replace(t) { " ".repeat(it.value.length) } }

    private val REF_PATTERNS = listOf(
        Regex("""upi\s*ref(?:erence)?\.?\s*(?:no\.?|number)?\s*[:\-]?\s*(\d{9,})""", I),
        Regex("""\bUPI[/:]\s*P2[AM]/(\d{9,})""", I),
        Regex("""\bUPI/(?:DR|CR|REVERSAL)/(\d{9,})""", I),
        Regex("""\bupi\s+(\d{12})\b""", I),
        Regex("""\bUPI[/:]\s*(\d{12})\b""", I),
        Regex("""\(UPI\s*(?:ref)?\s*[:\-]?\s*(\d{9,})\)""", I),
        Regex("""\b(?:rrn|utr)\s*(?:no\.?)?\s*[:\-]?\s*([A-Z0-9]{9,})""", I),
        Regex("""(?<!\b(?:loan|policy|folio) )\bref(?:\.|erence)?\s*(?:no\.?|num(?:ber)?|id)?\s*[:\-]?\s*(\d{6,})""", I),
        Regex("""\btxn\s*(?:id|no\.?)\s*[:\-]?\s*([A-Z0-9]{8,})""", I),
    )

    private val ACCOUNT_PATTERNS = listOf(
        Regex("""\bcard\s*(?:no\.?)?\s*(?:ending|ending with|ending in)?\s*[:\-]?\s*[x*]*\s*(\d{4})\b""", I),
        Regex("""\b(?:a/c|acct|account|ac)\.?\s*(?:no\.?)?\s*[:\-]?\s*[x*.]*\s*(\d{3,6})\b""", I),
        Regex("""\b(?:a/c|acct|account|ac)\.?\s*(?:no\.?)?\s*[:\-]?\s*\d{0,4}[x*]+\s*(\d{3,6})\b""", I),
        Regex("""\bbank\s+[x*]{2,}(\d{3,6})\b""", I),
    )

    private val COUNTERPARTY_PATTERNS = listOf(
        Regex("""\bUPI[/:]\s*P2[AM]/\d+/([A-Za-z0-9 &.@_\-]+?)(?:\s+(?:not you|on|ref)|[/.,]|$)""", I),
        Regex("""\bUPI/(?:DR|CR)/\d+/([^/]+?)/""", I),
        // A UPI handle is almost always the other side (an email domain has a dot after it).
        Regex("""\b([\w.\-]+@[A-Za-z][A-Za-z0-9]+)\b(?!\.[A-Za-z])""", I),
        Regex("""\bNEFT\s*Cr-[A-Z0-9]{11}-([^\-]+?)-""", I),
        Regex("""\b(?:trf|transfer) (?:to|from)\s+([A-Za-z0-9 &.'’\-]+?)(?:\s+(?:ref\w*|on|upi)\b|[.,]|$)""", I),
        Regex(""";\s*([A-Za-z0-9 &.'’\-]+?)\s+credited""", I),
        Regex("""\bTo\s+([A-Za-z0-9 &.'’\-]+?)\s+On\b""", I),
        Regex("""\binfo\b:?\s*([A-Za-z0-9 *&'’\-]+?)(?:[.,]|\s+avl\b|$)""", I),
        // "Rs 500 paid to Domino's via UPI": the closing word keeps prose out.
        Regex("""(?<!\b(?:alert|e-?mail|mail|sms|statement|notification) (?:was |has been |is )?)\b(?:paid|sent)\s+(?:(?:rs\.?|inr|₹)\s*[\d,]+(?:\.\d+)?\s+)?to\s+(?:vpa\s+)?([A-Za-z0-9 &.'’\-]+?)\s+(?:via|using|through)\b""", I),
        Regex("""\bat\s+([A-Za-z0-9 &.'’*_\-]+?)(?:\s+(?:on|via|ref|txn|for|using|with|in|from|is|was|against)\b|[.,]|$)""", I),
        Regex("""\bon\s+([A-Za-z][\w &*.'’\-]{1,38}?)\.?\s+(?:avl|available)\b""", I),
        Regex("""\b(?:IST|hrs)\s+([A-Za-z][\w &*.'’\-]{1,38}?)\s+(?:avl|available)\b""", I),
        Regex("""\btowards\s+(?:UPI/|NEFT/|IMPS/)?([A-Za-z0-9 &.'’\-]+?)(?:[.,]|\s+(?:on|total|new|avl|via|from|through)\b|$)""", I),
        Regex("""\b(?:from|by)\s+([A-Za-z0-9 &.'’\-]+?)(?:\s+(?:on|ref|via|upi|in)\b|[.(,]|$)""", I),
    )

    private val CARD_BILL_NAME = Regex("""\bcred\b|cc ?bill|credit ?card|cardbill""", I)

    /** Paying this payee settles a card bill. */
    fun isCardBillName(name: String): Boolean = CARD_BILL_NAME.containsMatchIn(name)

    fun isBusinessSender(sender: String): Boolean {
        val s = sender.trim()
        if (s.startsWith("+") || s.all { it.isDigit() }) return false
        return BUSINESS_SENDER.matches(s)
    }

    fun parse(sender: String, body: String, timestamp: Long): Result {
        if (!isBusinessSender(sender)) return Result.Ignored
        val text = body.take(MAX_CHARS).replace(Regex("""\s+"""), " ").trim()
        // One-time passwords come first: such a message is neither read nor kept, even as "skipped".
        if (CODE_TO_ENTER.containsMatchIn(text)) return Result.Ignored
        if (OTP.containsMatchIn(text) && (OTP_CODE.containsMatchIn(text) || OTP.containsMatchIn(OTP_ADVICE.replace(text, " ")))) return Result.Ignored
        if (NEVER_A_PAYMENT.any { it.containsMatchIn(text) }) return Result.Ignored
        val said = blank(text, NOT_SAID)
        val hasAccount = NAMES_ACCOUNT.containsMatchIn(text) || ACCOUNT_PATTERNS.any { it.containsMatchIn(text) }
        val moved = if (hasAccount) MOVED.find(said) else null
        if (moved == null && (COMING_UP.containsMatchIn(text) || PROMO.containsMatchIn(text))) return Result.Ignored

        val balanceMatch = BALANCE.find(text)
        val limitMatch = LIMIT.find(text)
        val firstInr = Amounts.CURRENCY_AMOUNT.find(text)?.range?.first ?: Int.MAX_VALUE
        FOREIGN_AMOUNT.find(text)?.let { if (it.range.first < firstInr || limitMatch?.range?.contains(firstInr) == true) return Result.Unparsed("foreign currency") }
        val promo = PROMO.containsMatchIn(text)
        // An offer's own figure ("Win Rs 1,000! Rs 500 debited") may come first.
        val stated = (if (promo) moved?.let { it.groups[1] ?: it.groups[2] } else null) ?: firstAmountOutside(text, balanceMatch?.range, limitMatch?.range) ?: moved?.let { it.groups[1] ?: it.groups[2] } ?: run {
            return if (DEBIT_WORDS.containsMatchIn(said) || CREDIT_WORDS.containsMatchIn(said))
                Result.Unparsed("no amount") else Result.Ignored
        }
        val amount = Amounts.toPaise(stated.value) ?: return Result.Unparsed("no amount")
        if (amount <= 0) return Result.Ignored
        // "Rs 1.5 Lakh" would be read as Rs 1.50.
        if (BIG_UNIT.containsMatchIn(text.substring(stated.range.last + 1))) return Result.Unparsed("amount in lakh or crore")

        val creditAt = CREDIT_WORDS.find(said)?.range?.first ?: Int.MAX_VALUE
        // "Your Debit Card a/c is credited": the card's name is only a direction when nothing else is.
        val debitWord = DEBIT_WORDS.find(blank(said, listOf(DEBIT_CARD))) ?: if (creditAt == Int.MAX_VALUE) DEBIT_WORDS.find(said) else null
        val debitAt = debitWord?.range?.first ?: Int.MAX_VALUE
        val lower = said.lowercase()
        val failedWords = FAILED.containsMatchIn(lower) || BOUNCED.containsMatchIn(lower) && !CHARGES.containsMatchIn(lower)
        if (debitAt == Int.MAX_VALUE && creditAt == Int.MAX_VALUE && !failedWords) {
            // Only a promise or a condition: nothing has happened.
            if (said != text && (DEBIT_WORDS.containsMatchIn(text) || CREDIT_WORDS.containsMatchIn(text))) return Result.Ignored
            // Balance-only messages ("Avl bal in A/c XX12 is Rs 5,000") have no movement.
            return if (Regex("""\bbal(?:ance)?\b""").containsMatchIn(lower)) Result.Ignored else Result.Unparsed("no direction")
        }
        // A failed attempt with no verb ("UPI transaction of Rs 300 has failed") was an outgoing payment.
        var direction = if (debitAt <= creditAt) Direction.DEBIT else Direction.CREDIT
        if (SENT_TO_YOU.containsMatchIn(text)) direction = Direction.CREDIT
        // A promised or conditional refund was blanked with the rest: the money hasn't come back yet.
        // A debit that mentions refunds afterwards ("Refund if any …") is still a debit.
        val paidOutAt = moved?.takeIf { PAID_OUT.containsMatchIn(it.value) }?.range?.first ?: Int.MAX_VALUE
        val refunded = Regex("""(?<!non[- ])\brefund(?:ed|s)?\b""").findAll(lower).any { it.value == "refunded" || it.range.first < paidOutAt || "credited" in lower }

        val kind = when {
            failedWords && !lower.contains("revers") && !refunded -> Kind.FAILED
            lower.contains("revers") -> Kind.REVERSAL
            refunded -> Kind.REFUND
            lower.contains("cashback") && direction == Direction.CREDIT -> Kind.CASHBACK
            Regex("""payment (?:of .{0,25})?(?:has been )?received.{0,40}credit card|received (?:your )?payment.{0,60}credit card|credit card.{0,60}payment.{0,20}received|thank you for (?:the )?payment""").containsMatchIn(lower) -> Kind.BILL_PAYMENT
            Regex("""\batm\b(?! pin)|cash withdraw|withdrawn""").containsMatchIn(lower) -> Kind.CASH_WITHDRAWAL
            Regex("""added to (?:your )?[\w ]{0,20}(?:wallet|balance)|wallet (?:top ?up|load)|add money""").containsMatchIn(lower) && !lower.contains("meal") -> Kind.WALLET_TOPUP
            else -> Kind.PAYMENT
        }
        if (kind == Kind.REVERSAL || kind == Kind.REFUND || kind == Kind.BILL_PAYMENT && !lower.contains("debited")) {
            direction = Direction.CREDIT
        }

        if (direction == Direction.CREDIT) {
            // A biller confirming the user's payment, or a shop starting a refund: nothing has come in yet.
            val fromSomeone = refOf(text) != null || VPA.containsMatchIn(text) || Regex("""\b(?:from|via)\b""").containsMatchIn(lower)
            if (!hasAccount && (kind == Kind.PAYMENT && !fromSomeone && RECEIPT.containsMatchIn(text) || kind == Kind.REFUND && REFUND_STARTED.containsMatchIn(text))) return Result.Ignored
            // "Rs 5,00,000 credited to A/c XX4821! Apply now": a real credit says when, or what's left. Otherwise the user decides.
            if (promo && balanceMatch == null && refOf(text) == null && !DATE.containsMatchIn(OFFER_ENDS.replace(text, " "))) return Result.Unparsed("may be an offer")
        }

        val channel = when {
            // "care@bank.com" in a footer is an email address, not a UPI ID.
            lower.contains("upi") || Regex("""[\w.\-]+@[a-z]+\b(?!\.[a-z])""").containsMatchIn(lower) -> Channel.UPI
            lower.contains("card") -> Channel.CARD
            kind == Kind.CASH_WITHDRAWAL -> Channel.ATM
            Regex("""\b(neft|imps|rtgs|net ?banking)\b""").containsMatchIn(lower) -> Channel.NETBANKING
            lower.contains("wallet") -> Channel.WALLET
            else -> Channel.OTHER
        }

        val counterparty = findCounterparty(text)
        val billByName = counterparty != null && isCardBillName(counterparty)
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

    private val VPA = Regex("""\b[\w.\-]+@[a-z][a-z0-9]+\b""", I)

    /** The UPI / UTR / reference number in [text], as [parse] reads it (for records read another way, e.g. on-device AI). */
    fun refOf(text: String): String? = REF_PATTERNS.firstNotNullOfOrNull { it.find(text)?.groupValues?.get(1) }?.uppercase()

    /** The balance quoted in [text] ("Avl Bal Rs 5,000"), if any. */
    fun balanceOf(text: String): Long? = BALANCE.find(text.replace(LIMIT, " "))?.groupValues?.get(1)?.let(Amounts::toPaise)

    private fun firstAmountOutside(text: String, exclude: IntRange?, exclude2: IntRange? = null): MatchGroup? {
        fun ok(r: IntRange) = (exclude == null || r.first !in exclude) && (exclude2 == null || r.first !in exclude2)
        for (p in listOf(Amounts.CURRENCY_AMOUNT, VERB_AMOUNT, Amounts.AMOUNT_THEN_CURRENCY))
            p.findAll(text).firstOrNull { ok(it.range) }?.let { return it.groups[1] }
        return null
    }

    private val NOT_A_NAME = Regex("""^(?:your|you|a/?c|acct|account|card|bank|upi|the|ur|rs\.?|inr|vpa|atm|app|merchant|beneficiary|payee|imps|neft|rtgs|nach|ecs|net ?banking|mobile ?banking|\d+.*)$""", I)

    internal fun findCounterparty(text: String): String? {
        for (p in COUNTERPARTY_PATTERNS) {
            for (m in p.findAll(text)) {
                val v = m.groupValues[1].trim().trim('.', ',', '-', '\'', '’', ' ')
                if (v.length < 2 || v.length > 40) continue
                if (NOT_A_NAME.matches(v)) continue
                if (Regex("""\b(?:a/c|acct|account|card)\b|[x*]{2,}\d|\bac\s*x\d|^(?:rs|inr)\.?\s*\d|^(?:reversal|refund|your|the)\b""", I).containsMatchIn(v)) continue
                return v
            }
        }
        return null
    }
}
