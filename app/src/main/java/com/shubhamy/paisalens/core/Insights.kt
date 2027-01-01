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
    /** On an account the user marked "Not mine": left out of every total, still listed under the account. */
    val notMine: Boolean = false,
    /** The account it counts under: a linked debit card's parent account, else [accountLast4]. */
    val rollupLast4: String? = accountLast4,
    /** Display name of that account ("Salary account", "HDFC ••1234"), for "How you paid". */
    val accountName: String? = null,
    /** False when [merchant] only says how the money moved ("UPI payment"): such rows are not one payee. */
    val named: Boolean = merchant != Categorizer.UNNAMED,
) {
    val counts get() = !excluded && !notMine && kind != Kind.FAILED

    /** How summaries treat this row, with the reason when it is in no total. */
    sealed interface Counting {
        data object Spending : Counting
        data object Income : Counting
        data object Refund : Counting
        data object Failed : Counting
        data object NotMine : Counting
        data object Excluded : Counting
        /** Counted, but its category is neither spending, income nor a refund (transfer, card bill, …). */
        data class Outside(val category: Category) : Counting
    }
    val counting: Counting get() = when {
        // Failed first: "Mark as failed" also excludes.
        kind == Kind.FAILED -> Counting.Failed
        notMine -> Counting.NotMine
        excluded -> Counting.Excluded
        isSpend -> Counting.Spending
        isRefund -> Counting.Refund
        isIncome -> Counting.Income
        else -> Counting.Outside(category)
    }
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
    val zone: ZoneId = ZoneId.systemDefault(),
    /** The month's spending rows, for drill-downs that are easier as ids. */
    val spendRows: List<TxnView> = emptyList(),
) {
    /** "How you paid": spending per account (linked cards under their account), by display name; null key = no account named. */
    val byAccount: List<Pair<String?, Long>> get() = spendRows.groupBy { it.rollupLast4 }
        .map { (k, v) -> k to v.sumOf { it.amountPaise } }.sortedByDescending { it.second }
    fun accountLabel(last4: String?): String = last4?.let { l -> spendRows.firstOrNull { it.rollupLast4 == l }?.accountName ?: "A/c ••$l" } ?: "Other / not shown"
    fun accountDrill(last4: String?) = f(accountLabel(last4)).copy(ids = spendRows.filter { it.rollupLast4 == last4 }.mapTo(HashSet()) { it.id }).copy(basis = Basis.SPEND)

    val netSpentPaise get() = (spentPaise - refundsPaise).coerceAtLeast(0)

    // Drill-downs: the transactions behind each number above.
    private fun f(title: String) = TxnFilter.month(month, zone, title = title)
    val spentDrill get() = TxnFilter.spent(month, zone)
    val incomeDrill get() = f("Income").copy(basis = Basis.INCOME)
    val refundsDrill get() = f("Refunds").copy(basis = Basis.REFUNDS)
    /** [txnCount]: every counted transaction, in or out. */
    val countDrill get() = f("Transactions").copy(basis = Basis.COUNTED)
    fun categoryDrill(c: Category) = f(c.label).copy(category = c).copy(basis = Basis.SPEND)
    /** [topMerchants] group by display name, so this goes by ids rather than merchant key. */
    fun merchantDrill(name: String) = f(name).copy(ids = spendRows.filter { it.merchant == name }.mapTo(HashSet()) { it.id }).copy(basis = Basis.SPEND)
    fun channelDrill(ch: Channel) = f(Insights.channelLabel(ch)).copy(ids = spendRows.filter { it.channel == ch }.mapTo(HashSet()) { it.id }).copy(basis = Basis.SPEND)
}

/** A time-of-day bucket: hours [fromHour, toHour), wrapping past midnight. */
data class TimeBucket(val label: String, val fromHour: Int, val toHour: Int)

/** [ids]: the payments that made it recurring (near the typical amount). */
data class Recurring(val merchant: String, val typicalPaise: Long, val intervalDays: Int, val occurrences: Int, val lastTimestamp: Long, val nextExpected: Long,
                     val ids: Set<Long> = emptySet())

/** [drill]: the transactions behind it (every insight has one). */
data class Insight(val emoji: String, val title: String, val detail: String, val drill: TxnFilter)

class Insights(private val zone: ZoneId = ZoneId.systemDefault()) {

    companion object {
        /** "By time of day" on Insights. Night includes the 4 am hour. */
        val TIME_BUCKETS = listOf(TimeBucket("Morning", 5, 12), TimeBucket("Afternoon", 12, 17), TimeBucket("Evening", 17, 22), TimeBucket("Night", 22, 5))
        /** The late-night insight: 10 pm to 4 am. */
        const val LATE_FROM = 22
        const val LATE_TO = 4
        fun channelLabel(ch: Channel) = ch.name.lowercase().replaceFirstChar { it.uppercase() }.replace("Upi", "UPI").replace("Atm", "ATM").replace("Netbanking", "Net banking")
    }

    /** Spending in [month] on [day]: the weekday bars. */
    fun weekdayDrill(month: YearMonth, day: DayOfWeek) =
        TxnFilter.month(month, zone, title = day.getDisplayName(java.time.format.TextStyle.FULL, java.util.Locale.ENGLISH) + "s").copy(weekday = day.value).copy(basis = Basis.SPEND)

    /** Spending in [month] between [from] and [to] (exclusive, may wrap): the time-of-day bars. */
    fun hourDrill(month: YearMonth, from: Int, to: Int, title: String = "${TxnFilter.hourLabel(from)} – ${TxnFilter.hourLabel(to)}") =
        TxnFilter.month(month, zone, title = title).copy(hourFrom = from, hourTo = to).copy(basis = Basis.SPEND)

    /** Totals per [TIME_BUCKETS] entry from [byHour] output. */
    fun bucketTotals(hours: Map<Int, Long>): List<Pair<TimeBucket, Long>> =
        TIME_BUCKETS.map { b -> b to hours.filterKeys { TxnFilter.inHours(it, b.fromHour, b.toHour) }.values.sum() }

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
            zone = zone,
            spendRows = spends,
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
        txns.filter { it.isSpend && it.named }.groupBy { Similarity.key(it.merchant) }.forEach { (_, list) ->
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
                out += Recurring(last.merchant, median, period.roundToInt(), similar.size, last.timestamp, last.timestamp + (period * 86_400_000).toLong(), similar.mapTo(HashSet()) { it.id })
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
                "${Amounts.format(cur.netSpentPaise)} so far this month, ${Amounts.format(prev.netSpentPaise)} last month.",
                cur.spentDrill.let { it.copy(subtitle = "${it.subtitle} · ${Amounts.format(prev.netSpentPaise)} last month") })
        }
        // Category spikes against the average of the previous three months.
        val history = (1..3).map { summary(txns, now.minusMonths(it.toLong())) }.filter { it.spentPaise > 0 }
        if (history.size >= 2) {
            for ((cat, amt) in cur.byCategory) {
                val avg = history.map { h -> h.byCategory.firstOrNull { it.first == cat }?.second ?: 0L }.average()
                if (avg > 0 && amt >= avg * 1.5 && amt - avg >= 500_00) {
                    out += Insight(cat.emoji, "${cat.label} is ${(amt / avg * 100 - 100).roundToInt()}% above usual",
                        "${Amounts.format(amt)} this month vs about ${Amounts.format(avg.toLong())} a month before.",
                        cur.categoryDrill(cat).let { it.copy(subtitle = "${it.subtitle} · usually about ${Amounts.format(avg.toLong())}") })
                }
            }
        }
        val named = cur.spendRows.filter { it.named }.mapTo(HashSet()) { it.merchant }
        cur.topMerchants.firstOrNull { it.first in named }?.let { (m, amt) ->
            if (cur.spentPaise > 0) out += Insight("🏪", "Top merchant: $m", "${Amounts.format(amt)}, ${(amt * 100 / cur.spentPaise)}% of this month's spending.", cur.merchantDrill(m))
        }
        val subs = recurring(txns)
        if (subs.isNotEmpty()) {
            val monthly = subs.sumOf { it.typicalPaise * 30 / it.intervalDays.coerceAtLeast(1) }
            out += Insight("🔁", "${subs.size} regular payment${if (subs.size > 1) "s" else ""} found", "About ${Amounts.format(monthly / 100 * 100)} a month, e.g. ${subs.take(3).joinToString { it.merchant }}.",
                recurringDrill(txns, subs, TxnFilter(title = "Regular payments", subtitle = "Payments to ${subs.size} regular payee${if (subs.size > 1) "s" else ""} · about ${Amounts.format(monthly / 100 * 100)} a month")))
        }
        val nowRows = txns.filter { monthOf(it.timestamp) == now }
        val weekend = byWeekday(nowRows)
        val we = (weekend[DayOfWeek.SATURDAY] ?: 0) + (weekend[DayOfWeek.SUNDAY] ?: 0)
        val total = weekend.values.sum()
        if (total > 0 && we * 100 / total >= 45) out += Insight("🎉", "Weekends take ${we * 100 / total}% of your spending", "Saturdays and Sundays are only 29% of the days.",
            TxnFilter.month(now, zone, title = "Weekend spending").copy(ids = weekendIds(nowRows)).copy(basis = Basis.SPEND))
        val late = byHour(nowRows).filterKeys { TxnFilter.inHours(it, LATE_FROM, LATE_TO) }.values.sum()
        if (cur.spentPaise > 0 && late * 100 / cur.spentPaise >= 15) out += Insight("🌙", "Late-night spending: ${Amounts.format(late)}", "${late * 100 / cur.spentPaise}% of this month's spending happened between 10 pm and 4 am.",
            hourDrill(now, LATE_FROM, LATE_TO, "Late-night spending"))
        return out
    }

    /** Spending on Saturdays and Sundays among [rows]. */
    fun weekendIds(rows: List<TxnView>): Set<Long> = rows.filter { it.isSpend }
        .filter { Instant.ofEpochMilli(it.timestamp).atZone(zone).dayOfWeek.let { d -> d == DayOfWeek.SATURDAY || d == DayOfWeek.SUNDAY } }.mapTo(HashSet()) { it.id }

    /** The payments that made [subs] recurring, within [base]'s range. */
    fun recurringDrill(txns: List<TxnView>, subs: List<Recurring>, base: TxnFilter): TxnFilter {
        val ids = subs.flatMapTo(HashSet()) { it.ids }
        return base.copy(basis = Basis.SPEND, ids = txns.filter { it.id in ids && base.matches(it, zone) }.mapTo(HashSet()) { it.id })
    }
}
