package com.shubhamy.paisalens.core

import com.shubhamy.paisalens.data.TxnEntity
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** What the user switched on in the share preview. Everything here is off until they do. */
data class ShareOptions(
    val account: Boolean = false,
    val reference: Boolean = false,
    val note: Boolean = false,
    /** Phone numbers and UPI IDs used as a name, in full. */
    val fullIds: Boolean = false,
)

/**
 * Exactly what leaves the app, already redacted: the text and the picture are both made from this and
 * nothing else, so a field that isn't here can't be in either. Original messages and balances never are.
 */
data class ShareContent(
    val title: String,
    val amount: String,
    val details: List<String> = emptyList(),
    val sections: List<Section> = emptyList(),
) {
    data class Section(val title: String?, val rows: List<Row>, val more: Int = 0)
    data class Row(val name: String, val detail: String?, val amount: String)

    fun asText(): String = buildList {
        add("$title: $amount")
        addAll(details)
        for (s in sections) {
            add("")
            s.title?.let { add("$it:") }
            s.rows.forEach { r -> add("• ${r.name}: ${r.amount}" + (r.detail?.let { " ($it)" } ?: "")) }
            if (s.more > 0) add(moreText(s.more))
        }
        add("")
        add(FOOTER)
    }.joinToString("\n")

    companion object {
        const val FOOTER = "Shared from Paisa Lens. Not a payment receipt."
        private const val MAX_ROWS = 10
        private const val MAX_NOTE = 300
        private const val ONE_ACCOUNT = "One account"
        private val DAY = DateTimeFormatter.ofPattern("EEE, d MMM yyyy", Locale.ENGLISH)
        private val TIME = DateTimeFormatter.ofPattern("h:mm a", Locale.ENGLISH)

        fun moreText(n: Int) = "+ $n more"

        fun of(t: TxnEntity, o: ShareOptions, zone: ZoneId = ZoneId.systemDefault()): ShareContent {
            val (what, joiner) = wording(t)
            val name = t.counterparty?.takeIf { it.isNotBlank() }?.let { safe(Categorizer.displayName(it), o) }
            return ShareContent(
                title = if (name == null) what else "$what $joiner $name",
                amount = Amounts.format(t.amountPaise),
                details = listOfNotNull(
                    date(t.timestamp, t.timeKnown, zone),
                    t.category.label,
                    if (o.account) t.accountLast4?.let { "Account ••$it" } else null,
                    if (o.reference) t.ref?.takeIf { it.isNotBlank() }?.let { "Reference $it" } else null,
                    if (o.note) t.note?.trim()?.takeIf { it.isNotEmpty() }?.let { "Note: ${it.take(MAX_NOTE)}" } else null,
                ),
            )
        }

        /** A filtered list. [accountNames]: every name the user's accounts go by, so none slips out through a title. */
        fun of(r: DrillResult, accountNames: Collection<String>, o: ShareOptions, zone: ZoneId = ZoneId.systemDefault()): ShareContent {
            // Only rows in the total, so the list adds up.
            val rows = r.rows.filter { it.counts }
            val names = accountNames + r.rows.mapNotNull { it.accountName }
            val d = r.drill
            val wholeAccount = d.basis == Basis.ALL && d.accountLast4 != null && d.merchantKey == null && d.category == null
            // The amount shared is what was spent, never the budget.
            val title = if (wholeAccount && !o.account) ONE_ACCOUNT else if (d.title == "Overall budget") "Spending" else heading(d.title, names, o).ifEmpty { "Transactions" }
            return ShareContent(
                title = title,
                amount = r.amountText,
                details = listOfNotNull(
                    heading(d.subtitle, names, o).takeIf { it.isNotEmpty() && it != title },
                    r.breakdownText,
                    r.countText,
                ),
                sections = section(null, rows.size, rows.take(MAX_ROWS).map {
                    ShareContent.Row(safe(it.merchant, o), date(it.timestamp, false, zone),
                        (if (it.direction == Direction.CREDIT) "+" else "−") + Amounts.format(it.amountPaise))
                }),
            )
        }

        /** The month on Insights: spending only. */
        fun of(s: MonthSummary, o: ShareOptions): ShareContent = ShareContent(
            title = "Spent in ${TxnFilter.monthLabel(s.month)}",
            amount = Amounts.format(s.netSpentPaise),
            details = if (s.refundsPaise > 0) listOf("${Amounts.format(s.spentPaise)} spent − ${Amounts.format(s.refundsPaise)} refunds") else emptyList(),
            sections = section("By category", s.byCategory.size, s.byCategory.take(MAX_ROWS).map { (c, v) -> Row(c.label, null, Amounts.format(v)) }) +
                section("Where it went most", 0, s.topMerchants.take(5).map { (m, v) -> Row(safe(m, o), null, Amounts.format(v)) }),
        )

        private fun section(title: String?, total: Int, rows: List<Row>) =
            if (rows.isEmpty()) emptyList() else listOf(Section(title, rows, (total - rows.size).coerceAtLeast(0)))

        /** What happened, and the word before the other side's name. */
        private fun wording(t: TxnEntity): Pair<String, String> {
            val out = t.direction == Direction.DEBIT
            val side = if (out) "to" else "from"
            return when (t.kind) {
                Kind.FAILED -> "Failed payment" to side
                Kind.REFUND -> "Refund" to side
                Kind.REVERSAL -> "Reversed payment" to side
                Kind.CASHBACK -> "Cashback" to side
                Kind.BILL_PAYMENT -> (if (out) "Bill paid" else "Bill payment received") to side
                Kind.WALLET_TOPUP -> "Wallet top-up" to side
                Kind.CASH_WITHDRAWAL -> "Cash withdrawn" to "at"
                Kind.PAYMENT -> when {
                    t.category == Category.TRANSFER -> "Own-account transfer" to side
                    out -> "Paid" to side
                    t.category == Category.REFUND -> "Refund" to side
                    else -> "Received" to side
                }
            }
        }

        private fun date(at: Long, withTime: Boolean, zone: ZoneId) =
            Instant.ofEpochMilli(at).atZone(zone).let { it.format(DAY) + if (withTime) ", " + it.format(TIME) else "" }

        /**
         * A list's title or subtitle. Narrower lists carry their parent's title in "a · b · c" form, so each part
         * is checked: one naming an account is replaced whole, and one with another figure (a budget, last
         * month's total, a share of income) is left out.
         */
        private fun heading(s: String, accountNames: Collection<String>, o: ShareOptions): String {
            // Account names first, as a nickname can contain the separator.
            val text = if (o.account) s else accountNames.filter { it.isNotBlank() }.sortedByDescending { it.length }
                .fold(s) { t, name -> if (t in CATEGORY_LABELS) t else wholeWords(name).replace(t, ONE_ACCOUNT) }
            return text.split(" · ").map { it.trim() }.filter { it.isNotEmpty() && '₹' !in it && '%' !in it }
                .map { if (!o.account && (ONE_ACCOUNT in it || MASKED_DIGITS.containsMatchIn(it))) ONE_ACCOUNT else safe(it, o) }
                .distinct().joinToString(" · ")
        }

        private val CATEGORY_LABELS = Category.entries.map { it.label }.toSet()

        private fun wholeWords(name: String) = Regex("""(?<![\p{L}\p{N}])${Regex.escape(name.trim())}(?![\p{L}\p{N}])""", RegexOption.IGNORE_CASE)

        private val MASKED_DIGITS = Regex("""[•xX*]{2,}[\s-]*\d{2,}""")
        private val UPI_ID = Regex("""([\p{L}\p{N}._+-]+)@([\p{L}\p{N}.-]+)""")
        /** Phone, account and reference numbers, however they are spaced: five digits or more. */
        private val LONG_NUMBER = Regex("""[+(]?\d(?:[\s().-]{0,2}\d){4,}""")
        /** "A/c ending 5678", "account no 1234". */
        private val ACCOUNT_DIGITS = Regex("""(\b(?:a/?c|acct?|account|card|ending|no)\b[^\d]{0,12})\d{3,}""", RegexOption.IGNORE_CASE)
        private val ONLY_DIGITS = Regex("""^\s*\d{3,}\s*$""")
        /** A statement row used as a name can run on into the balance. */
        private val BALANCE = Regex("""\s*\b(?:(?:avl|avbl|avail|available|clear|closing|a/?c)\b[\s.:]*)?bal(?:ance)?\b[\s.:]*(?:is\s*)?(?:(?:rs|inr)\b[\s.:]*|₹\s*)?[\d,]+.*$""", RegexOption.IGNORE_CASE)

        private fun safe(name: String, o: ShareOptions): String {
            val s = BALANCE.replace(name, "")
            if (o.fullIds) return s
            val ids = UPI_ID.replace(s) { m -> m.groupValues[1].take(2) + "••••@" + m.groupValues[2] }
            val numbers = LONG_NUMBER.replace(ids) { m ->
                val d = m.value.filter(Char::isDigit)
                (if (d.length >= 10) d.take(2) else "") + "••••" + d.takeLast(2)
            }
            val short = ACCOUNT_DIGITS.replace(numbers) { it.groupValues[1] + "••••" }
            return ONLY_DIGITS.replace(MASKED_DIGITS.replace(short) { m -> if (m.value.startsWith("••••")) m.value else "••••" }, "••••")
        }
    }
}
