package com.shubhamy.paisalens.core

import java.time.Instant
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.TextStyle
import java.util.Locale

/**
 * Which transactions a summary number is made of. Every set field must match (AND); null =
 * any. Mirrored in TxnFilter.swift: keep field names and meanings identical.
 *
 * [from] is inclusive and [to] exclusive (epoch ms). [weekday] is ISO (Mon = 1 .. Sun = 7).
 * [hourFrom] is inclusive and [hourTo] exclusive, in local time, and the range wraps past
 * midnight when [hourTo] <= [hourFrom] (22..4 = 22:00 to 03:59); [hourTo] may be 24, and a missing
 * end defaults to 0 / 24. An hour range only matches
 * transactions with a known time (statement rows have none). [ids] is an explicit set, used
 * where a summary already holds its list. Merchant "Unknown" never matches a [merchantKey]. [accountLast4]
 * also matches rows on a debit card linked to that account (TxnView.rollupLast4).
 *
 * [basis] says which matching rows belong to the number and with what sign (the spec's
 * fields can't express "counted spending" or net-of-refunds); see [Basis].
 */
data class TxnFilter(
    val basis: Basis = Basis.ALL,
    val from: Long? = null,
    val to: Long? = null,
    val direction: Direction? = null,
    val kinds: Set<Kind>? = null,
    val category: Category? = null,
    val merchantKey: String? = null,
    val accountLast4: String? = null,
    val weekday: Int? = null,
    val hourFrom: Int? = null,
    val hourTo: Int? = null,
    val ids: Set<Long>? = null,
    val title: String = "",
    val subtitle: String = "",
) {
    fun matches(t: TxnView, zone: ZoneId = ZoneId.systemDefault()): Boolean {
        if (from != null && t.timestamp < from) return false
        if (to != null && t.timestamp >= to) return false
        if (ids != null && t.id !in ids) return false
        if (direction != null && t.direction != direction) return false
        if (kinds != null && t.kind !in kinds) return false
        if (category != null && t.category != category) return false
        // An account includes its linked debit cards.
        if (accountLast4 != null && t.accountLast4 != accountLast4 && t.rollupLast4 != accountLast4) return false
        if (!basis.includes(t)) return false
        if (weekday != null || hourFrom != null || hourTo != null) {
            val at = Instant.ofEpochMilli(t.timestamp).atZone(zone)
            if (weekday != null && at.dayOfWeek.value != weekday) return false
            if ((hourFrom != null || hourTo != null) && (!t.timeKnown || !inHours(at.hour, hourFrom ?: 0, hourTo ?: 24))) return false
        }
        if (merchantKey != null && (t.merchant == "Unknown" || Similarity.key(t.merchant) != merchantKey)) return false
        return true
    }

    /** Matching transactions, newest first. */
    fun apply(views: List<TxnView>, zone: ZoneId = ZoneId.systemDefault()): List<TxnView> =
        views.filter { matches(it, zone) }.sortedWith(compareByDescending<TxnView> { it.timestamp }.thenByDescending { it.id })

    /** The header total of [rows] (already filtered), by the same rule as the tapped number. */
    fun total(rows: List<TxnView>): DrillTotal {
        val counted = rows.filter { it.counts }
        val spent = rows.filter { it.isSpend }.sumOf { it.amountPaise }
        val refunds = rows.filter { it.isRefund }.sumOf { it.amountPaise }
        val income = rows.filter { it.isIncome }.sumOf { it.amountPaise }
        val inP = counted.filter { it.direction == Direction.CREDIT }.sumOf { it.amountPaise }
        val outP = counted.filter { it.direction == Direction.DEBIT }.sumOf { it.amountPaise }
        val n = counted.size
        return when (basis) {
            Basis.SPEND -> DrillTotal("Spent", spent, n, inP, outP)
            Basis.NET_SPEND -> DrillTotal(if (refunds > 0) "Spent, after refunds" else "Spent", (spent - refunds).coerceAtLeast(0), n, inP, outP)
            Basis.REFUNDS -> DrillTotal("Refunds", refunds, n, inP, outP)
            Basis.INCOME -> DrillTotal("Income", income, n, inP, outP)
            Basis.FLOW -> DrillTotal("Kept (income − spending)", income - (spent - refunds).coerceAtLeast(0), n, inP, outP)
            Basis.COUNTED, Basis.ALL -> when {
                inP == 0L -> DrillTotal("Paid out", outP, n, inP, outP)
                outP == 0L -> DrillTotal("Received", inP, n, inP, outP)
                else -> DrillTotal(DrillTotal.NET, inP - outP, n, inP, outP, signed = true)
            }
        }
    }

    /** The rows, their total and breakdown chips. */
    fun run(views: List<TxnView>, zone: ZoneId = ZoneId.systemDefault()): DrillResult {
        val rows = apply(views, zone)
        return DrillResult(this, rows, total(rows), breakdown(rows))
    }

    /** Top 5 merchants (or categories, once narrowed to one merchant), each a narrower filter whose total is the chip's amount. */
    private fun breakdown(rows: List<TxnView>): List<Chip> {
        fun chips(groups: Map<*, List<TxnView>>, make: (Any?, List<TxnView>) -> Pair<String, TxnFilter>): List<Chip> =
            groups.entries.map { (k, l) -> val (label, f) = make(k, l); Chip(label, f.total(l).paise, f) }
                .filter { it.paise != 0L }.sortedByDescending { kotlin.math.abs(it.paise) }.take(5)
        if (merchantKey == null) {
            val groups = rows.filter { it.merchant != "Unknown" }.groupBy { Similarity.key(it.merchant) }.filterKeys { it.isNotEmpty() }
            if (groups.size >= 2) return chips(groups) { k, l ->
                val name = l.groupingBy { it.merchant }.eachCount().maxBy { it.value }.key
                name to copy(merchantKey = k as String, title = name, subtitle = context)
            }
        }
        if (category == null) {
            val groups = rows.groupBy { it.category }
            if (groups.size >= 2) return chips(groups) { c, _ -> c as Category; "${c.emoji} ${c.label}" to copy(category = c, title = c.label, subtitle = context) }
        }
        return emptyList()
    }

    data class Chip(val label: String, val paise: Long, val drill: TxnFilter)

    /** "Title · subtitle", for the subtitle of a narrower drill-down. */
    val context get() = listOf(title, subtitle).filter { it.isNotBlank() }.joinToString(" · ")

    companion object {
        /** [hour] in [from, to), wrapping past midnight when to <= from. */
        fun inHours(hour: Int, from: Int, to: Int): Boolean = if (from < to) hour in from until to else hour >= from || hour < to

        fun month(m: YearMonth, zone: ZoneId = ZoneId.systemDefault(), title: String = "", subtitle: String = monthLabel(m)): TxnFilter =
            months(m, m, zone, title, subtitle)

        /** [start] to [end], both inclusive. */
        fun months(start: YearMonth, end: YearMonth, zone: ZoneId = ZoneId.systemDefault(), title: String = "", subtitle: String = rangeLabel(start, end)): TxnFilter =
            TxnFilter(from = start.atDay(1).atStartOfDay(zone).toInstant().toEpochMilli(),
                to = end.plusMonths(1).atDay(1).atStartOfDay(zone).toInstant().toEpochMilli(), title = title, subtitle = subtitle)

        fun monthLabel(m: YearMonth) = m.month.getDisplayName(TextStyle.FULL, Locale.ENGLISH) + " " + m.year
        fun rangeLabel(start: YearMonth, end: YearMonth) = if (start == end) monthLabel(start)
            else "${start.month.getDisplayName(TextStyle.SHORT, Locale.ENGLISH)} ${start.year} – ${end.month.getDisplayName(TextStyle.SHORT, Locale.ENGLISH)} ${end.year}"
        /** Spending minus refunds in [m]: the "Spent in <month>" hero, overall budget and trend bars. */
        fun spent(m: YearMonth, zone: ZoneId = ZoneId.systemDefault(), title: String = "Spent") = month(m, zone, title = title).copy(basis = Basis.NET_SPEND)

        /** Every payment to a merchant (same [Similarity.key]), all time: recurring rows, upcoming bills. */
        fun merchant(name: String, subtitle: String = "All payments") =
            TxnFilter(basis = Basis.SPEND, merchantKey = Similarity.key(name), title = name, subtitle = subtitle)

        /** Every transaction on an account or card, all time. */
        fun account(last4: String, title: String) = TxnFilter(basis = Basis.ALL, accountLast4 = last4, title = title, subtitle = "All transactions")

        fun hourLabel(h: Int) = when { h == 0 -> "12 am"; h < 12 -> "$h am"; h == 12 -> "12 pm"; else -> "${h - 12} pm" }
    }
}

/**
 * Which matching rows belong to a number, and its sign. Same names and meanings as iOS
 * (all / counted / spend / netSpend / refunds / income / flow). The row rules are the
 * properties the summaries use ([TxnView.isSpend] etc.), so a row the user excludes or
 * deletes leaves the summary and the drill-down alike.
 */
enum class Basis {
    /** Everything, excluded and failed rows too; the total uses only counted rows (money in − money out). */
    ALL,
    /** Not excluded and not failed; total = paid out, received, or in − out when both. */
    COUNTED,
    /** Counted spending ([TxnView.isSpend]): categories, merchants, weekdays, hours. */
    SPEND,
    /** Spending and refunds; total = spending − refunds, never below zero (hero, budgets, trend bars). */
    NET_SPEND,
    REFUNDS,
    INCOME,
    /** Income, spending and refunds; total = income − net spending (what was kept). */
    FLOW;

    fun includes(t: TxnView): Boolean = when (this) {
        ALL -> true
        COUNTED -> t.counts
        SPEND -> t.isSpend
        NET_SPEND -> t.isSpend || t.isRefund
        REFUNDS -> t.isRefund
        INCOME -> t.isIncome
        FLOW -> t.isSpend || t.isRefund || t.isIncome
    }
}

/** The header of a drill-down. [paise] is negative only for a net outflow or a negative saving. */
data class DrillTotal(val label: String, val paise: Long, val count: Int, val inPaise: Long, val outPaise: Long, val signed: Boolean = false) {
    companion object { const val NET = "Money in − money out" }
}

data class DrillResult(
    val drill: TxnFilter,
    /** Newest first. */
    val rows: List<TxnView>,
    val total: DrillTotal,
    val chips: List<TxnFilter.Chip>,
) {
    val totalPaise get() = total.paise
    val inPaise get() = total.inPaise
    val outPaise get() = total.outPaise
    /** Rows that count (ALL also lists excluded and failed ones). */
    val countedCount get() = total.count

    // The header's lines, shared by the screen and what the user shares from it.
    val amountText get() = (if (total.signed && total.paise > 0) "+" else if (total.paise < 0) "−" else "") + Amounts.format(kotlin.math.abs(total.paise))
    val breakdownText get() = when {
        total.signed -> "${total.label} · in ${Amounts.format(total.inPaise)}, out ${Amounts.format(total.outPaise)}"
        drill.basis == Basis.NET_SPEND && total.inPaise > 0 -> "${Amounts.format(total.outPaise)} spent − ${Amounts.format(total.inPaise)} refunds"
        else -> null
    }
    val countText get() = (if (total.signed) "" else "${total.label} · ") + "${total.count} transaction${if (total.count == 1) "" else "s"}"
}
