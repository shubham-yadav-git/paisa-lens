package com.shubhamy.paisalens.core

import java.time.DayOfWeek
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.roundToInt

/** The read-only view of a transaction used for analysis. */
data class TxnView(
    val id: Long,
    val amountPaise: Long,
    val direction: Direction,
    val kind: Kind,
    val category: Category,
    val merchant: String,
    val timestamp: Long,
    val channel: Channel = Channel.OTHER,
    /** False for statement-only rows, whose time of day is unknown. */
    val timeKnown: Boolean = true,
    val excluded: Boolean = false,
    /** Account or card the money moved on, when the alert said. */
    val accountLast4: String? = null,
    /** The counterparty as written (before display clean-up), for bill-payment matching. */
    val counterparty: String? = null,
) {
    val counts get() = !excluded && kind != Kind.FAILED
    val isSpend get() = counts && direction == Direction.DEBIT && category.isSpending
    val isRefund get() = counts && direction == Direction.CREDIT && category == Category.REFUND
    val isIncome get() = counts && direction == Direction.CREDIT && category == Category.INCOME
}

data class MonthSummary(
    val month: YearMonth,
    val spentPaise: Long,
    val refundsPaise: Long,
    val incomePaise: Long,
    val byCategory: List<Pair<Category, Long>>,
    val topMerchants: List<Pair<String, Long>>,
    val byChannel: List<Pair<Channel, Long>>,
    val txnCount: Int,
) {
    val netSpentPaise get() = (spentPaise - refundsPaise).coerceAtLeast(0)
}

data class Recurring(val merchant: String, val typicalPaise: Long, val intervalDays: Int, val occurrences: Int, val lastTimestamp: Long, val nextExpected: Long)

data class Insight(val emoji: String, val title: String, val detail: String)

class Insights(private val zone: ZoneId = ZoneId.systemDefault()) {

    fun monthOf(ts: Long): YearMonth = YearMonth.from(Instant.ofEpochMilli(ts).atZone(zone))

    fun summary(txns: List<TxnView>, month: YearMonth): MonthSummary {
        val inMonth = txns.filter { monthOf(it.timestamp) == month }
        val spends = inMonth.filter { it.isSpend }
        return MonthSummary(
            month = month,
            spentPaise = spends.sumOf { it.amountPaise },
            refundsPaise = inMonth.filter { it.isRefund }.sumOf { it.amountPaise },
            incomePaise = inMonth.filter { it.isIncome }.sumOf { it.amountPaise },
            byCategory = spends.groupBy { it.category }.mapValues { (_, v) -> v.sumOf { it.amountPaise } }.toList().sortedByDescending { it.second },
            topMerchants = spends.groupBy { it.merchant }.mapValues { (_, v) -> v.sumOf { it.amountPaise } }.toList().sortedByDescending { it.second }.take(10),
            byChannel = spends.groupBy { it.channel }.mapValues { (_, v) -> v.sumOf { it.amountPaise } }.toList().sortedByDescending { it.second },
            txnCount = inMonth.count { it.counts },
        )
    }

    /** Net spending for each of the last [months] months ending at [end], oldest first. */
    fun trend(txns: List<TxnView>, end: YearMonth, months: Int = 6): List<Pair<YearMonth, Long>> =
        (months - 1 downTo 0).map { end.minusMonths(it.toLong()) }.map { m -> m to summary(txns, m).netSpentPaise }

    fun byWeekday(txns: List<TxnView>): Map<DayOfWeek, Long> =
        txns.filter { it.isSpend }.groupBy { Instant.ofEpochMilli(it.timestamp).atZone(zone).dayOfWeek }
            .mapValues { (_, v) -> v.sumOf { it.amountPaise } }

    /** Spending by hour of day; statement-only rows (unknown time) are left out. */
    fun byHour(txns: List<TxnView>): Map<Int, Long> =
        txns.filter { it.isSpend && it.timeKnown }.groupBy { Instant.ofEpochMilli(it.timestamp).atZone(zone).hour }
            .mapValues { (_, v) -> v.sumOf { it.amountPaise } }

    /** Subscriptions and other regular payments: same merchant, similar amount, steady interval. */
    fun recurring(txns: List<TxnView>): List<Recurring> {
        val out = mutableListOf<Recurring>()
        txns.filter { it.isSpend && it.merchant != "Unknown" }.groupBy { Similarity.key(it.merchant) }.forEach { (_, list) ->
            val sorted = list.sortedBy { it.timestamp }
            if (sorted.size < 2) return@forEach
            val median = sorted.map { it.amountPaise }.sorted()[sorted.size / 2]
            val similar = sorted.filter { abs(it.amountPaise - median) <= median / 10 }
            if (similar.size < 2) return@forEach
            val gaps = similar.zipWithNext { a, b -> ((b.timestamp - a.timestamp) / 86_400_000.0) }
            // Use the median gap: one late or skipped payment shouldn't hide a subscription.
            val medianGap = gaps.sorted()[gaps.size / 2]
            val period = listOf(7.0, 14.0, 30.0, 91.0, 365.0).minBy { abs(it - medianGap) }
            val tolerance = if (period <= 14) 1.5 else period * 0.2
            val onBeat = gaps.count { abs(it - period) <= tolerance }
            // Short periods need more evidence and near-identical amounts (food orders are not subscriptions).
            val enough = when {
                period <= 14 -> similar.size >= 4 && similar.all { abs(it.amountPaise - median) <= median / 50 }
                period <= 30 -> similar.size >= 3 || (similar.size == 2 && onBeat == 1)
                else -> similar.size >= 2
            }
            if (enough && onBeat * 10 >= gaps.size * 7) {
                val last = similar.last()
                out += Recurring(last.merchant, median, period.roundToInt(), similar.size, last.timestamp, last.timestamp + (period * 86_400_000).toLong())
            }
        }
        return out.sortedByDescending { it.typicalPaise }
    }

    /** Plain-language observations for the dashboard. */
    fun insights(txns: List<TxnView>, now: YearMonth): List<Insight> {
        val out = mutableListOf<Insight>()
        val cur = summary(txns, now)
        val prev = summary(txns, now.minusMonths(1))
        if (prev.netSpentPaise > 0 && cur.netSpentPaise > 0) {
            val pct = ((cur.netSpentPaise - prev.netSpentPaise) * 100.0 / prev.netSpentPaise).roundToInt()
            if (abs(pct) >= 10) out += Insight(if (pct > 0) "📈" else "📉",
                "Spending ${if (pct > 0) "up" else "down"} ${abs(pct)}% vs last month",
                "${Amounts.format(cur.netSpentPaise)} so far this month, ${Amounts.format(prev.netSpentPaise)} last month.")
        }
        // Category spikes against the average of the previous three months.
        val history = (1..3).map { summary(txns, now.minusMonths(it.toLong())) }.filter { it.spentPaise > 0 }
        if (history.size >= 2) {
            for ((cat, amt) in cur.byCategory) {
                val avg = history.map { h -> h.byCategory.firstOrNull { it.first == cat }?.second ?: 0L }.average()
                if (avg > 0 && amt >= avg * 1.5 && amt - avg >= 500_00) {
                    out += Insight(cat.emoji, "${cat.label} is ${(amt / avg * 100 - 100).roundToInt()}% above usual",
                        "${Amounts.format(amt)} this month vs about ${Amounts.format(avg.toLong())} a month before.")
                }
            }
        }
        cur.topMerchants.firstOrNull()?.let { (m, amt) ->
            if (cur.spentPaise > 0) out += Insight("🏪", "Top merchant: $m", "${Amounts.format(amt)}, ${(amt * 100 / cur.spentPaise)}% of this month's spending.")
        }
        val subs = recurring(txns)
        if (subs.isNotEmpty()) {
            val monthly = subs.sumOf { it.typicalPaise * 30 / it.intervalDays.coerceAtLeast(1) }
            out += Insight("🔁", "${subs.size} regular payment${if (subs.size > 1) "s" else ""} found", "About ${Amounts.format(monthly / 100 * 100)} a month, e.g. ${subs.take(3).joinToString { it.merchant }}.")
        }
        val weekend = byWeekday(txns.filter { monthOf(it.timestamp) == now })
        val we = (weekend[DayOfWeek.SATURDAY] ?: 0) + (weekend[DayOfWeek.SUNDAY] ?: 0)
        val total = weekend.values.sum()
        if (total > 0 && we * 100 / total >= 45) out += Insight("🎉", "Weekends take ${we * 100 / total}% of your spending", "Saturdays and Sundays are only 29% of the days.")
        val late = byHour(txns.filter { monthOf(it.timestamp) == now }).filterKeys { it >= 22 || it < 4 }.values.sum()
        if (cur.spentPaise > 0 && late * 100 / cur.spentPaise >= 15) out += Insight("🌙", "Late-night spending: ${Amounts.format(late)}", "${late * 100 / cur.spentPaise}% of this month's spending happened between 10 pm and 4 am.")
        return out
    }
}
