package com.shubhamy.paisalens.core

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

/** What the phone's built-in model says about one message, exactly as it answered (docs/specs/on-device-ai.md). */
data class AiCandidate(
    val isTransaction: Boolean,
    /** As written in the message, e.g. "1,250.00". */
    val amount: String?,
    /** "DEBIT" or "CREDIT". */
    val direction: String?,
    val merchant: String?,
    val date: String?,
    val accountLast4: String?,
    /** payment / refund / reversal / failed / bill payment / cash withdrawal. */
    val kind: String?,
    val confidence: Double,
)

/** The OS's answer about the on-device model. */
enum class AiStatus { AVAILABLE, DOWNLOADABLE, DOWNLOADING, UNAVAILABLE }

/**
 * The phone's built-in language model (Android: ML Kit GenAI Prompt API on Gemini Nano, AICore;
 * iOS: Foundation Models). Nothing leaves the phone. Implementations never log message text.
 */
interface MessageReader {
    suspend fun status(): AiStatus
    suspend fun isAvailable(): Boolean = status() == AiStatus.AVAILABLE
    /** Null when the model gave no usable answer. */
    suspend fun read(text: String, sender: String, timestamp: Long): AiCandidate?
    /** A second opinion on two records that may be one payment (smarter-duplicates spec §4). */
    suspend fun compare(a: PairSide, b: PairSide): AiPairOpinion? = null
    /** 1–2 sentences from the "Why this?" line texts, and nothing else (null: no answer). */
    suspend fun summarize(lines: List<String>): String? = null
    /** When [status] is DOWNLOADABLE: ask the OS to fetch the model. */
    suspend fun requestDownload() {}
}

/** No on-device model (tests, and the default before the platform reader is set). */
object NoMessageReader : MessageReader {
    override suspend fun status() = AiStatus.UNAVAILABLE
    override suspend fun read(text: String, sender: String, timestamp: Long): AiCandidate? = null
}

/** The UI rule: AI actions show only when the OS says the model is ready and the user left it on. */
object AiUi {
    fun showActions(status: AiStatus, enabled: Boolean) = enabled && status == AiStatus.AVAILABLE
    fun statusText(status: AiStatus) = when (status) {
        AiStatus.AVAILABLE -> "Available"
        AiStatus.DOWNLOADABLE -> "Available after a one-time model download by the system"
        AiStatus.DOWNLOADING -> "Model downloading (by the system)"
        AiStatus.UNAVAILABLE -> "Not supported on this phone"
    }
}

/**
 * Checks a model answer against the message itself. The model is never trusted blindly: every
 * field must be backed by the original text, else it's dropped or the whole answer rejected.
 * Pure; mirrored in AiValidation.swift.
 */
object AiValidation {
    sealed interface Result {
        data class Accepted(val record: ParsedRecord) : Result
        data class Rejected(val reason: Reason) : Result
    }

    enum class Reason(val label: String) {
        NOT_TRANSACTION("Not a transaction"),
        NOT_ALLOWED("Looks like an OTP, offer, balance or dues message"),
        NO_AMOUNT("No amount"),
        AMOUNT_NOT_IN_TEXT("The amount isn't in the message"),
        DIRECTION_CONFLICT("Debit / credit doesn't match the message"),
        LOW_CONFIDENCE("Not sure whether money came in or went out"),
    }

    const val MIN_CONFIDENCE_NO_WORD = 0.8

    private val I = RegexOption.IGNORE_CASE
    private const val NUM = """(\d{1,3}(?:,\d{2,3})+(?:\.\d{1,2})?|\d+(?:\.\d{1,2})?)"""

    private val NEVER = listOf(
        Regex("""\botp\b|one[ -]time password|verification code|\bcode is\b|do not share""", I),
        Regex("""pre-?approved|apply now|\boffer\b|win (?:rs|inr|₹|up)|congratulations|bit\.ly|limited period|click here|\bt&c\b""", I),
        Regex("""is due|due on|due date|total (?:amount )?due|minimum (?:amount )?due|will be (?:auto[- ]?)?debited|overdue|payment reminder|has requested|collect request""", I),
    )
    private val DEBIT_WORDS = Regex("""\b(debited|debit|spent|sent|paid|withdrawn|withdrawal|purchase|deducted|dr|(?:trf|transfer(?:red)?) to)\b""", I)
    private val CREDIT_WORDS = Regex("""\b(credited|credit|received|deposited|refund(?:ed)?|reversed|reversal|cr|(?:trf|transfer(?:red)?) from)\b""", I)
    private val NOT_MOVEMENT = Regex("""\b(?:credit|debit)\s+card\b|\bcredit\s+(?:limit|line)\b|\bcr(?:edit)?\.?\s*lmt\b""", I)
    private val LIMIT_WORD = Regex("""\b(?:limit|lmt)\b""", I)
    private val BALANCE_WORD = Regex("""\b(?:avl|avbl|available|aval|clr|closing)?\.?\s*bal(?:ance)?\b""", I)
    /** "Rs 500 sent to your a/c" — a debit verb that means money came in. */
    private val SENT_TO_YOU = Regex("""\b(?:sent|transferred|paid)\b.{0,30}\bto your\b""", I)
    /** Numbers right after a balance / limit word are not the transaction amount. */
    private val BALANCE_AMOUNT = Regex("""(?:bal(?:ance)?|lmt|limit)\.?\s*(?:is|:|-)?\s*(?:rs\.?|inr|₹)?\s*[:.]?\s*$NUM""", I)
    private val NUMBER = Regex("""(?<![\dA-Za-z*,])$NUM(?![\d,])""")
    private val DATE_TOKEN = Regex(
        """\b(\d{1,2}[/\-.]\d{1,2}[/\-.]\d{2,4}|\d{4}-\d{1,2}-\d{1,2}|\d{1,2}[ \-/]?[A-Za-z]{3}[ \-/,]*\d{2,4}|[A-Za-z]{3} \d{1,2},? \d{4})\b""")

    fun validate(c: AiCandidate, text: String, sender: String, timestamp: Long, rawHash: String, zone: ZoneId = ZoneId.systemDefault()): Result {
        if (!c.isTransaction) return Result.Rejected(Reason.NOT_TRANSACTION)
        if (NEVER.any { it.containsMatchIn(text) }) return Result.Rejected(Reason.NOT_ALLOWED)
        // "Credit Card", "credit limit" name things, they don't say money moved.
        val words = text.replace(NOT_MOVEMENT, " ")
        val debitAt = DEBIT_WORDS.find(words)?.range?.first
        val creditAt = CREDIT_WORDS.find(words)?.range?.first
        // The message's own direction, by the same rule as SmsParser: the first word wins; "sent to your a/c" is money in.
        val textDir = when {
            SENT_TO_YOU.containsMatchIn(words) -> Direction.CREDIT
            debitAt == null && creditAt == null -> null
            creditAt == null || (debitAt != null && debitAt <= creditAt) -> Direction.DEBIT
            else -> Direction.CREDIT
        }
        // Balance- or limit-only: a balance and no word saying money moved.
        if (textDir == null && (BALANCE_WORD.containsMatchIn(text) || LIMIT_WORD.containsMatchIn(text))) return Result.Rejected(Reason.NOT_ALLOWED)

        // Amount: parsed with the app's own parser, and present in the text (not only as the balance).
        val amount = c.amount?.let(::parseAmount)?.takeIf { it > 0 } ?: return Result.Rejected(Reason.NO_AMOUNT)
        val balances = BALANCE_AMOUNT.findAll(text).mapNotNull { Amounts.toPaise(it.groupValues[1]) }.toList()
        fun minusBalances(r: Regex) = r.findAll(text).mapNotNull { Amounts.toPaise(it.groupValues[1]) }.toMutableList().also { l -> balances.forEach { l.remove(it) } }
        // Amounts marked Rs / INR / ₹ when the message has any (so a year, phone number or ref can't pass); bare numbers otherwise.
        val inText = minusBalances(Amounts.CURRENCY_AMOUNT).ifEmpty { minusBalances(NUMBER) }
        if (amount !in inText) return Result.Rejected(Reason.AMOUNT_NOT_IN_TEXT)

        // Direction must agree with any explicit word; with none, only a confident answer is taken.
        val dir = when (c.direction?.trim()?.uppercase(Locale.ROOT)) { "DEBIT", "DR" -> Direction.DEBIT; "CREDIT", "CR" -> Direction.CREDIT; else -> null }
            ?: return Result.Rejected(Reason.DIRECTION_CONFLICT)
        if (textDir != null) {
            if (dir != textDir) return Result.Rejected(Reason.DIRECTION_CONFLICT)
        } else if (c.confidence < MIN_CONFIDENCE_NO_WORD) return Result.Rejected(Reason.LOW_CONFIDENCE)

        val last4 = c.accountLast4?.filter(Char::isDigit)?.takeIf { it.length in 3..6 }?.takeLast(4)
            ?.takeIf { Regex("""(?<!\d)\d*$it(?!\d)""").containsMatchIn(text) }
        val merchant = c.merchant?.trim()?.takeIf { it.length >= 3 && text.contains(it, ignoreCase = true) }?.take(40)
        val ts = dateFor(c.date, text, timestamp, zone)
        val lower = text.lowercase()
        val kind = kindOf(c.kind, dir)
        val channel = when {
            lower.contains("upi") || Regex("""[\w.\-]+@[a-z]+\b(?!\.[a-z])""").containsMatchIn(lower) -> Channel.UPI
            lower.contains("card") -> Channel.CARD
            kind == Kind.CASH_WITHDRAWAL || Regex("""\batm\b""").containsMatchIn(lower) -> Channel.ATM
            Regex("""\b(neft|imps|rtgs|net ?banking)\b""").containsMatchIn(lower) -> Channel.NETBANKING
            lower.contains("wallet") -> Channel.WALLET
            else -> Channel.OTHER
        }
        return Result.Accepted(ParsedRecord(
            source = Source.SMS, sender = sender, timestamp = ts, amountPaise = amount, direction = dir, kind = kind, channel = channel,
            ref = SmsParser.refOf(text), accountLast4 = last4, counterparty = merchant, balancePaise = SmsParser.balanceOf(text),
            rawHash = rawHash, raw = text,
        ))
    }

    /** "₹1,250.00", "Rs. 450", "INR 99" -> paise. */
    fun parseAmount(s: String): Long? {
        val t = s.replace(Regex("""(?i)rs\.?|inr|₹"""), "").trim()
        return Regex("""^$NUM$""").find(t)?.groupValues?.get(1)?.let(Amounts::toPaise)
    }

    private fun kindOf(k: String?, dir: Direction): Kind = when (k?.trim()?.lowercase(Locale.ROOT)?.replace('_', ' ')) {
        "refund" -> if (dir == Direction.CREDIT) Kind.REFUND else Kind.PAYMENT
        "reversal" -> if (dir == Direction.CREDIT) Kind.REVERSAL else Kind.PAYMENT
        "failed" -> Kind.FAILED
        "bill payment" -> Kind.BILL_PAYMENT
        "cash withdrawal" -> if (dir == Direction.DEBIT) Kind.CASH_WITHDRAWAL else Kind.PAYMENT
        else -> Kind.PAYMENT
    }

    /**
     * The message's own time, unless the text names a different day (by more than a day): then that
     * day at noon. A date the model gives is used only if it is in the text.
     */
    private fun dateFor(modelDate: String?, text: String, timestamp: Long, zone: ZoneId): Long {
        val fromModel = modelDate?.trim()?.takeIf { it.length >= 5 && text.contains(it, ignoreCase = true) }?.let(::parseDay)
        val day = fromModel ?: DATE_TOKEN.findAll(text).firstNotNullOfOrNull { parseDay(it.groupValues[1]) } ?: return timestamp
        val msgDay = Instant.ofEpochMilli(timestamp).atZone(zone).toLocalDate()
        if (kotlin.math.abs(day.toEpochDay() - msgDay.toEpochDay()) <= 1) return timestamp
        return day.atTime(StatementImporter.STATEMENT_HOUR, 0).atZone(zone).toInstant().toEpochMilli()
    }

    /** The app's date helpers, plus the SMS form "24Dec26". */
    private fun parseDay(s: String): LocalDate? {
        StatementImporter.parseDate(s)?.let { return it.toLocalDate() }
        val m = Regex("""^(\d{1,2})([A-Za-z]{3})(\d{2,4})$""").find(s.replace(" ", "")) ?: return null
        return StatementImporter.parseDate("${m.groupValues[1]} ${m.groupValues[2]} ${m.groupValues[3]}")?.toLocalDate()
    }

    /** "₹450 to Swiggy · debit · HDFC ••1234 · 1 Dec": the preview shown before the user adds it. */
    fun preview(r: ParsedRecord, accountName: String?, zone: ZoneId = ZoneId.systemDefault()): String = buildList {
        add(Amounts.format(r.amountPaise) + (r.counterparty?.let { if (r.direction == Direction.DEBIT) " to $it" else " from $it" } ?: ""))
        add(if (r.direction == Direction.DEBIT) "debit" else "credit")
        if (r.kind != Kind.PAYMENT) add(r.kind.name.lowercase(Locale.ROOT).replace('_', ' '))
        accountName?.let { add(it) }
        add(Instant.ofEpochMilli(r.timestamp).atZone(zone).toLocalDate().format(java.time.format.DateTimeFormatter.ofPattern("d MMM", Locale.ENGLISH)))
    }.joinToString(" · ")

    /** The instruction given to the model; the message goes after it. JSON so the answer can be checked field by field. */
    val PROMPT = """
        You read Indian bank, UPI and card SMS. Answer with one JSON object only, no other text:
        {"isTransaction": true|false, "amount": "amount exactly as written", "direction": "DEBIT"|"CREDIT",
         "merchant": "who was paid or who paid, as written, or null", "date": "date as written, or null",
         "accountLast4": "last digits of the account or card, or null",
         "kind": "payment"|"refund"|"reversal"|"failed"|"bill payment"|"cash withdrawal", "confidence": 0.0-1.0}
        OTPs, offers, reminders, balance-only and amount-due messages are not transactions.
        Message:
    """.trimIndent()

    /** Reads the model's answer (tolerates text around the JSON object). Null if there's no object. */
    fun parseAnswer(answer: String): AiCandidate? {
        val start = answer.indexOf('{'); val end = answer.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return runCatching {
            val o = org.json.JSONObject(answer.substring(start, end + 1))
            fun str(k: String) = if (!o.has(k) || o.isNull(k)) null else o.get(k).toString().trim().takeIf { it.isNotEmpty() && it != "null" }
            AiCandidate(o.optBoolean("isTransaction", false), str("amount"), str("direction"), str("merchant"), str("date"), str("accountLast4"),
                str("kind"), o.optDouble("confidence", 0.0).takeIf { !it.isNaN() } ?: 0.0)
        }.getOrNull()
    }
}
