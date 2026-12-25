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
 * midnight when [hourTo] <= [hourFrom] (22..4 = 22:00 to 03:59). An hour range only matches
 * transactions with a known time (statement rows have none). [ids] is an explicit set, used
 * where a summary already holds its list. Merchant "Unknown" never matches a [merchantKey].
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
        if (direction != null && t.direction != direction) return false
        if (kinds != null && t.kind !in kinds) return false
        if (category != null && t.category != category) return false
        if (accountLast4 != null && t.accountLast4 != accountLast4) return false
        if (ids != null && t.id !in ids) return false
        if (merchantKey != null && (t.merchant == "Unknown" || Similarity.key(t.merchant) != merchantKey)) return false
        if (weekday != null || hourFrom != null) {
            val at = Instant.ofEpochMilli(t.timestamp).atZone(zone)
            if (weekday != null && at.dayOfWeek.value != weekday) return false
            if (hourFrom != null && (!t.timeKnown || !inHours(at.hour, hourFrom, hourTo ?: ((hourFrom + 1) % 24)))) return false
        }
        return true
    }

    /** Matching transactions that belong to [basis], newest first. */
    fun apply(views: List<TxnView>, zone: ZoneId = ZoneId.systemDefault()): List<TxnView> =
        views.filter { basis.includes(it) && matches(it, zone) }.sortedByDescending { it.timestamp }

    /** The rows, their total under [basis]'s sign rules, and breakdown chips. */
    fun run(views: List<TxnView>, zone: ZoneId = ZoneId.systemDefault()): DrillResult {
        val rows = apply(views, zone)
        val counted = rows.filter { it.counts }
        val inP = counted.filter { it.direction == Direction.CREDIT }.sumOf { it.amountPaise }
        val outP = counted.filter { it.direction == Direction.DEBIT }.sumOf { it.amountPaise }
        val total = when (basis) {
            Basis.NET_SPEND -> (outP - inP).coerceAtLeast(0)
            Basis.SPEND -> outP
            Basis.INCOME, Basis.REFUNDS -> inP
            Basis.COUNTED -> inP + outP
            Basis.FLOW, Basis.ALL -> inP - outP
        }
        return DrillResult(this, rows, total, inP, outP, counted.size, breakdown(counted))
    }

    /** Top 5 merchants (or categories, once narrowed to one merchant), each a narrower filter. */
    private fun breakdown(rows: List<TxnView>): List<Chip> {
        fun weight(l: List<TxnView>) = l.sumOf { it.amountPaise }
        if (merchantKey == null) {
            val groups = rows.filter { it.merchant != "Unknown" }.groupBy { Similarity.key(it.merchant) }.filterKeys { it.isNotEmpty() }
            if (groups.size >= 2) return groups.entries.sortedByDescending { weight(it.value) }.take(5).map { (k, l) ->
                val name = l.groupingBy { it.merchant }.eachCount().maxBy { it.value }.key
                Chip(name, weight(l), copy(merchantKey = k, title = name, subtitle = context))
            }
        }
        if (category == null) {
            val groups = rows.groupBy { it.category }
            if (groups.size >= 2) return groups.entries.sortedByDescending { weight(it.value) }.take(5).map { (c, l) ->
                Chip("${c.emoji} ${c.label}", weight(l), copy(category = c, title = c.label, subtitle = context))
            }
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
        fun account(last4: String, title: String) = TxnFilter(basis = Basis.FLOW, accountLast4 = last4, title = title, subtitle = "All transactions")

        fun hourLabel(h: Int) = when { h == 0 -> "12 am"; h < 12 -> "$h am"; h == 12 -> "12 pm"; else -> "${h - 12} pm" }
    }
}

/**
 * Which matching rows belong to a number, and its sign. Same names and meanings as iOS
 * (all / counted / spend / netSpend / refunds / income / flow). The row rules are the
 * properties the summaries use ([TxnView.isSpend] etc.), so a row the user excludes or
 * deletes leaves the summary and the drill-down alike.
 */
enum class Basis(val label: String) {
    /** Every matching row, counted or not; total = counted money in − money out. */
    ALL("Money in − money out"),
    /** Counted rows (not excluded, not failed); total = their amounts added up (used with a direction/kind, e.g. card spend). */
    COUNTED("Total"),
    /** Counted spending ([TxnView.isSpend]): categories, merchants, weekdays, hours. */
    SPEND("Spent"),
    /** Spending minus refunds, never below zero: the hero, overall budget, trend bars. */
    NET_SPEND("Spent"),
    REFUNDS("Refunded"),
    INCOME("Received"),
    /** Like [ALL]; used for account history and savings (money in − money out). */
    FLOW("Money in − money out");

    fun includes(t: TxnView): Boolean = when (this) {
        ALL, FLOW -> true
        COUNTED -> t.counts
        SPEND -> t.isSpend
        NET_SPEND -> t.isSpend || t.isRefund
        REFUNDS -> t.isRefund
        INCOME -> t.isIncome
    }
}

data class DrillResult(
    val drill: TxnFilter,
    /** Newest first. */
    val rows: List<TxnView>,
    /** Same sign rules as the tapped number (see [Basis]). */
    val totalPaise: Long,
    val inPaise: Long,
    val outPaise: Long,
    /** Rows that count (FLOW also lists excluded and failed ones). */
    val countedCount: Int,
    val chips: List<TxnFilter.Chip>,
)
