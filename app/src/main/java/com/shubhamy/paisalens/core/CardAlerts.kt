package com.shubhamy.paisalens.core

import java.time.LocalDate
import java.time.Month

enum class CardEventType { STATEMENT, LIMIT, CREDIT_LIMIT }

/**
 * A credit-card fact read from an SMS: a statement (amount = total due), the available
 * limit after a transaction (amount = available limit), or a new total credit limit.
 */
data class CardEvent(
    val type: CardEventType,
    val cardLast4: String,
    val issuer: String,
    val amountPaise: Long,
    val minDuePaise: Long? = null,
    val dueDate: LocalDate? = null,
    val timestamp: Long,
)

/**
 * Credit-card statements and limits. Runs on every bank SMS next to [SmsParser] (which
 * ignores statements on purpose: no money moved). Mirrored in CardAlerts.swift; both pass
 * testdata/card-sms.json.
 */
object CardAlerts {
    private val I = RegexOption.IGNORE_CASE
    private const val NUM = """(\d{1,3}(?:,\d{2,3})+(?:\.\d{1,2})?|\d+(?:\.\d{1,2})?)"""
    private const val CUR = """(?:rs\.?|inr|₹)\s*[:.]?\s*"""

    private val OTP = Regex("""\botp\b|one[ -]time password|verification code""", I)
    /** Offers ("get a credit card with limit up to…") are never limit events. Links alone are fine: real statements carry them. */
    private val PROMO = Regex("""apply now|pre-?approved|get a credit card|upgrade to|lifetime free|limit up ?to""", I)
    /** Subscription / e-mandate "is due" notices are not card statements. */
    private val MANDATE = Regex("""e-?mandate|mandate|subscription|auto-?debit|autopay|standing instruction""", I)
    private val CARD_LAST4 = Regex("""\bcard\s*(?:no\.?)?\s*(?:ending|ending with|ending in)?\s*[:\-]?\s*[x*]*\s*(\d{4})\b""", I)
    private val CREDIT_CARD = Regex("""credit\s*card|\bcc\b""", I)
    private val DEBIT_CARD = Regex("""debit\s*card|\bdc\b""", I)
    private val ACCOUNT = Regex("""\b(?:a/c|acct|account)\b""", I)

    private val STATEMENT_TRIGGER = Regex("""statement|is due|due by|due date""", I)
    private val TOTAL = listOf(
        Regex("""total\s*(?:amount|amt)?\.?\s*(?:due|of)\s*(?:is)?\s*[:\-]?\s*$CUR$NUM""", I),
        Regex("""$CUR$NUM\s*(?:is\s*)?due\b""", I),
    )
    private val MIN = Regex("""min(?:imum)?\.?\s*(?:amount|amt)?\.?\s*(?:due|of)\s*(?:is)?\s*[:\-]?\s*$CUR$NUM""", I)
    /** The due date is the first full date after the word "due". */
    private val DUE_ANCHOR = Regex("""\bdue\b""", I)

    private val AVAILABLE = Regex("""(?:avl|avbl|available|aval)\.?\s*(?:credit\s*)?(?:lmt|limit)\s*(?:is)?\s*[:\-]?\s*(?:$CUR)?$NUM""", I)
    private val NEW_LIMIT = Regex("""limit\s*(?:has been|is)?\s*(?:increased|enhanced|revised)\s*to\s*$CUR$NUM""", I)

    private val DATE_NAMED = Regex("""\b(\d{1,2})[-/ ]?([A-Za-z]{3,9})[-/ ,]*(\d{4}|\d{2})\b""")
    private val DATE_NUMERIC = Regex("""\b(\d{1,2})[/-](\d{1,2})[/-](\d{4}|\d{2})\b""")

    fun parse(sender: String, body: String, timestamp: Long): CardEvent? {
        if (!SmsParser.isBusinessSender(sender)) return null
        val text = body.replace(Regex("""\s+"""), " ").trim()
        if (OTP.containsMatchIn(text)) return null
        val card = CARD_LAST4.find(text)?.groupValues?.get(1) ?: return null
        val credit = CREDIT_CARD.containsMatchIn(text)
        // Debit-card and bank-account alerts carry balances, not limits.
        if (!credit && (DEBIT_CARD.containsMatchIn(text) || ACCOUNT.containsMatchIn(text))) return null
        val issuer = Banks.name(sender)

        // Debit cards have no statements, so any other card statement is a credit card's ("SBI Card ending 1234").
        if (STATEMENT_TRIGGER.containsMatchIn(text) && !MANDATE.containsMatchIn(text)) {
            val total = TOTAL.firstNotNullOfOrNull { it.find(text)?.groupValues?.get(1)?.let(Amounts::toPaise) }
            if (total != null) {
                // A nil statement has nothing minimum to pay; otherwise unknown stays unknown.
                val min = MIN.find(text)?.groupValues?.get(1)?.let(Amounts::toPaise) ?: if (total == 0L) 0L else null
                return CardEvent(CardEventType.STATEMENT, card, issuer, total, min, dueDate(text), timestamp)
            }
        }
        if (PROMO.containsMatchIn(text)) return null
        NEW_LIMIT.find(text)?.let { m ->
            Amounts.toPaise(m.groupValues[1])?.let { return CardEvent(CardEventType.CREDIT_LIMIT, card, issuer, it, timestamp = timestamp) }
        }
        AVAILABLE.find(text)?.let { m ->
            Amounts.toPaise(m.groupValues[1])?.let { return CardEvent(CardEventType.LIMIT, card, issuer, it, timestamp = timestamp) }
        }
        return null
    }

    /** First full date after "due", so "statement for Dec-26" is never taken as the due date. */
    internal fun dueDate(text: String): LocalDate? {
        var from = 0
        while (true) {
            val anchor = DUE_ANCHOR.find(text, from) ?: return null
            val rest = text.substring(anchor.range.last + 1)
            date(rest)?.let { return it.second }
            from = anchor.range.last + 1
        }
    }

    /** Earliest date in [s] and where it starts: 30-AUG-26, 12 Jan 2027, 15-Jan-27, 05/01/2027 (DD/MM), 08-01-2027. */
    internal fun date(s: String): Pair<Int, LocalDate>? {
        val candidates = mutableListOf<Pair<Int, LocalDate>>()
        DATE_NAMED.findAll(s).forEach { m ->
            val month = month(m.groupValues[2]) ?: return@forEach
            of(m.groupValues[3], month, m.groupValues[1])?.let { candidates += m.range.first to it }
        }
        DATE_NUMERIC.findAll(s).forEach { m ->
            val month = m.groupValues[2].toIntOrNull() ?: return@forEach
            of(m.groupValues[3], month, m.groupValues[1])?.let { candidates += m.range.first to it }
        }
        return candidates.minByOrNull { it.first }
    }

    private fun of(year: String, month: Int, day: String): LocalDate? {
        val y = year.toIntOrNull()?.let { if (year.length == 2) 2000 + it else it } ?: return null
        return runCatching { LocalDate.of(y, month, day.toInt()) }.getOrNull()
    }

    private fun month(name: String): Int? {
        val n = name.lowercase()
        if (n.length < 3) return null
        return Month.entries.firstOrNull { m ->
            val full = m.name.lowercase()
            full.startsWith(n)
        }?.value
    }
}
