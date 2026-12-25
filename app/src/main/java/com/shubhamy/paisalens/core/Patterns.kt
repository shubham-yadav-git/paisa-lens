package com.shubhamy.paisalens.core

import java.time.DayOfWeek
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * The overall picture across many months: averages, where the money goes, how that is
 * changing, habits (small payments, weekends, time of day) and fixed commitments.
 * Pure computation over [TxnView]s; mirrored in Patterns.swift.
 */
data class CategoryShare(val category: Category, val totalPaise: Long, val pct: Int, val changePct: Int?, val drill: DrillDown)
data class MerchantStat(val merchant: String, val totalPaise: Long, val count: Int, val avgPaise: Long, val drill: DrillDown)

/**
 * The transactions behind each overview figure. Averages and other stats that are not a sum
 * drill into the rows they were computed from; the stat goes in the subtitle.
 */
data class PatternDrills(
    /** Spend / month: net spending over the full months. */
    val spend: DrillDown,
    val income: DrillDown,
    /** Saved: income minus net spending over the full months. */
    val saved: DrillDown,
    /** Each month of [PatternOverview.monthly]. */
    val months: Map<YearMonth, DrillDown>,
    /** All payments in the period (payments a month, average payment). */
    val payments: DrillDown,
    val small: DrillDown,
    val weekend: DrillDown?,
    val topWeekday: DrillDown?,
    val peakHour: DrillDown?,
    val lateNight: DrillDown?,
    val recurring: DrillDown?,
)

data class PatternOverview(
    val from: YearMonth,
    val to: YearMonth,
    val monthsCovered: Int,
    val totalSpentPaise: Long,
    val totalIncomePaise: Long,
    val avgMonthlySpendPaise: Long,
    val avgMonthlyIncomePaise: Long,
    /** Share of income kept; null without income. Can be negative. */
    val savingsRatePct: Int?,
    val monthly: List<Pair<YearMonth, Long>>,
    val highestMonth: Pair<YearMonth, Long>?,
    val lowestMonth: Pair<YearMonth, Long>?,
    val categories: List<CategoryShare>,
    val merchants: List<MerchantStat>,
    val paymentsPerMonth: Int,
    val avgPaymentPaise: Long,
    val smallCount: Int,
    val smallTotalPaise: Long,
    val smallPerMonthPaise: Long,
    val weekendDayVsWeekday: Double?,
    val topWeekday: DayOfWeek?,
    val peakHour: Int?,
    val lateNightPct: Int,
    val recurringMonthlyPaise: Long,
    val recurringCount: Int,
    val biggest: List<TxnView>,
    val highlights: List<Insight>,
    val drills: PatternDrills,
) {
    val isEmpty get() = totalSpentPaise == 0L && totalIncomePaise == 0L
}

class Patterns(private val zone: ZoneId = ZoneId.systemDefault()) {
    private val ins = Insights(zone)

    companion object {
        /** "Small" payments: chai, snacks, auto rides. They add up. */
        const val SMALL_LIMIT_PAISE = 200_00L
        /** Payments with a known time needed before saying anything about time of day. */
        const val MIN_TIMED = 10
    }

    /**
     * Overview of the [months] months ending at [end] (null = everything since the first
     * transaction). When [endIsPartial] (the month is still running), that month is shown in
     * [PatternOverview.monthly] but left out of averages, lowest month and trends.
     */
    fun overview(txns: List<TxnView>, end: YearMonth, months: Int?, endIsPartial: Boolean = end == YearMonth.now(zone)): PatternOverview {
        val first = txns.filter { it.counts }.minOfOrNull { it.timestamp }?.let(ins::monthOf) ?: end
        val start = if (months == null) minOf(first, end) else maxOf(end.minusMonths(months - 1L), minOf(first, end))
        val n = (ChronoUnit.MONTHS.between(start, end) + 1).toInt().coerceAtLeast(1)
        val inRange = txns.filter { val m = ins.monthOf(it.timestamp); m >= start && m <= end }
        val rangeText = TxnFilter.rangeLabel(start, end)
        fun range(title: String, subtitle: String = rangeText) = TxnFilter.months(start, end, zone, title, subtitle)
        val spends = inRange.filter { it.isSpend }
        val refunds = inRange.filter { it.isRefund }.sumOf { it.amountPaise }
        val spent = (spends.sumOf { it.amountPaise } - refunds).coerceAtLeast(0)
        val income = inRange.filter { it.isIncome }.sumOf { it.amountPaise }
        val monthly = (0 until n).map { start.plusMonths(it.toLong()) }.map { m -> m to ins.summary(txns, m).netSpentPaise }
        // Averages and comparisons use complete months; a running month would drag them down.
        val dropLast = endIsPartial && n > 1
        val full = if (dropLast) n - 1 else n
        val lastFull = if (dropLast) end.minusMonths(1) else end
        val fullRange = inRange.filter { !dropLast || ins.monthOf(it.timestamp) != end }
        val fullSpent = (fullRange.filter { it.isSpend }.sumOf { it.amountPaise } - fullRange.filter { it.isRefund }.sumOf { it.amountPaise }).coerceAtLeast(0)
        val fullIncome = fullRange.filter { it.isIncome }.sumOf { it.amountPaise }
        val withData = monthly.take(full).filter { it.second > 0 }

        // Category mix, and its direction: the last 3 months against the 3 before (needs 4+ months).
        val gross = spends.sumOf { it.amountPaise }.coerceAtLeast(1)
        val byCat = spends.groupBy { it.category }.mapValues { (_, v) -> v.sumOf { it.amountPaise } }
        fun catAvg(c: Category, from: YearMonth, count: Int): Double =
            (0 until count).map { from.plusMonths(it.toLong()) }.sumOf { m -> ins.summary(txns, m).byCategory.firstOrNull { it.first == c }?.second ?: 0L } / count.toDouble()
        val canTrend = full >= 4
        val recentN = if (full >= 6) 3 else 2
        val categories = byCat.entries.sortedByDescending { it.value }.map { (c, v) ->
            val change = if (!canTrend) null else {
                val recent = catAvg(c, lastFull.minusMonths(recentN - 1L), recentN)
                val before = catAvg(c, lastFull.minusMonths(2L * recentN - 1), recentN)
                if (before <= 0) null else ((recent - before) * 100 / before).roundToInt()
            }
            CategoryShare(c, v, (v * 100 / gross).toInt(), change, DrillDown(range(c.label).copy(category = c), Measure.SPEND))
        }
        val merchants = spends.filter { it.merchant != "Unknown" }.groupBy { Similarity.key(it.merchant) }.map { (key, list) ->
            val total = list.sumOf { it.amountPaise }
            val name = list.groupingBy { it.merchant }.eachCount().maxBy { it.value }.key
            // By ids: the group leaves out "Unknown", whose key another name could share.
            MerchantStat(name, total, list.size, total / list.size,
                DrillDown(range(name, "${list.size} payment${if (list.size > 1) "s" else ""} · about ${Amounts.format(total / list.size)} each · $rangeText")
                    .copy(merchantKey = key, ids = list.mapTo(HashSet()) { it.id }), Measure.SPEND))
        }.sortedByDescending { it.totalPaise }.take(8)

        val small = spends.filter { it.amountPaise < SMALL_LIMIT_PAISE }
        val byDay = spends.groupBy { Instant.ofEpochMilli(it.timestamp).atZone(zone).dayOfWeek }.mapValues { (_, v) -> v.sumOf { it.amountPaise } }
        val weekendTotal = (byDay[DayOfWeek.SATURDAY] ?: 0) + (byDay[DayOfWeek.SUNDAY] ?: 0)
        val weekdayTotal = byDay.values.sum() - weekendTotal
        val ratio = if (weekdayTotal > 0 && weekendTotal > 0) (weekendTotal / 2.0) / (weekdayTotal / 5.0) else null
        val timed = spends.filter { it.timeKnown }
        val hours = ins.byHour(spends)
        val timedTotal = hours.values.sum()
        val late = hours.filterKeys { TxnFilter.inHours(it, Insights.LATE_FROM, Insights.LATE_TO) }.values.sum()
        val recurring = ins.recurring(txns)
        val recurringMonthly = recurring.sumOf { it.typicalPaise * 30 / it.intervalDays.coerceAtLeast(1) } / 100 * 100

        val ids = { l: List<TxnView> -> l.mapTo(HashSet()) { it.id } }
        val fullText = if (full == 1) TxnFilter.monthLabel(lastFull) else "$full full months, ${TxnFilter.rangeLabel(start, lastFull)}"
        fun fullF(title: String, stat: String) = TxnFilter.months(start, lastFull, zone, title, "$stat · $fullText")
        val avgSpend = fullSpent / full / 100 * 100
        val avgIncome = fullIncome / full / 100 * 100
        val topDay = byDay.maxByOrNull { it.value }?.key
        val peak = if (timed.size < MIN_TIMED) null else timed.groupingBy { Instant.ofEpochMilli(it.timestamp).atZone(zone).hour }.eachCount().maxByOrNull { it.value }?.key
        val lateNightPct = if (timed.size < MIN_TIMED || timedTotal == 0L) 0 else (late * 100 / timedTotal).toInt()
        val paymentsPerMonth = fullRange.count { it.isSpend } / full
        val avgPayment = if (spends.isEmpty()) 0 else spends.sumOf { it.amountPaise } / spends.size / 100 * 100
        val smallPerMonth = fullRange.filter { it.isSpend && it.amountPaise < SMALL_LIMIT_PAISE }.sumOf { it.amountPaise } / full / 100 * 100
        val drills = PatternDrills(
            spend = DrillDown(fullF("Spending", "About ${Amounts.format(avgSpend)} a month"), Measure.NET_SPEND),
            income = DrillDown(fullF("Income", "About ${Amounts.format(avgIncome)} a month"), Measure.INCOME),
            saved = DrillDown(fullF("Kept from income", if (fullIncome > 0) "${((fullIncome - fullSpent) * 100 / fullIncome)}% of income" else "No income seen"), Measure.KEPT),
            months = monthly.associate { (m, _) -> m to DrillDown.spent(m, zone) },
            payments = DrillDown(range("Payments", "$paymentsPerMonth a month · ${Amounts.format(avgPayment)} on average · $rangeText"), Measure.SPEND),
            small = DrillDown(range("Small payments", "Under ${Amounts.format(SMALL_LIMIT_PAISE)} · about ${Amounts.format(smallPerMonth)} a month · $rangeText").copy(ids = ids(small)), Measure.SPEND),
            weekend = ratio?.let { DrillDown(range("Weekend spending", "A weekend day costs ${"%.1f".format(it)}× a weekday · $rangeText").copy(ids = ins.weekendIds(spends)), Measure.SPEND) },
            topWeekday = topDay?.let { d -> DrillDown(range(d.getDisplayName(java.time.format.TextStyle.FULL, java.util.Locale.ENGLISH) + "s", "Your biggest day · $rangeText").copy(weekday = d.value), Measure.SPEND) },
            // Busiest by number of payments: the count is the stat.
            peakHour = peak?.let { h -> DrillDown(range("${TxnFilter.hourLabel(h)} – ${TxnFilter.hourLabel((h + 1) % 24)}", "Your busiest hour · $rangeText").copy(hourFrom = h, hourTo = (h + 1) % 24), Measure.SPEND) },
            lateNight = if (lateNightPct > 0) DrillDown(range("Late night", "10 pm – 4 am · $lateNightPct% of timed spending · $rangeText").copy(hourFrom = Insights.LATE_FROM, hourTo = Insights.LATE_TO), Measure.SPEND) else null,
            recurring = if (recurring.isEmpty()) null else ins.recurringDrill(txns, recurring,
                range("Fixed commitments", "${recurring.size} regular payment${if (recurring.size > 1) "s" else ""} · about ${Amounts.format(recurringMonthly)} a month · $rangeText")),
        )

        val o = PatternOverview(
            from = start, to = end, monthsCovered = n,
            totalSpentPaise = spent, totalIncomePaise = income,
            // Whole rupees: averages with paise read as false precision.
            avgMonthlySpendPaise = avgSpend, avgMonthlyIncomePaise = avgIncome,
            savingsRatePct = if (fullIncome > 0) ((fullIncome - fullSpent) * 100 / fullIncome).toInt() else null,
            monthly = monthly,
            highestMonth = withData.maxByOrNull { it.second },
            lowestMonth = if (withData.size >= 2) withData.minByOrNull { it.second } else null,
            categories = categories, merchants = merchants,
            paymentsPerMonth = paymentsPerMonth,
            avgPaymentPaise = avgPayment,
            smallCount = small.size, smallTotalPaise = small.sumOf { it.amountPaise }, smallPerMonthPaise = smallPerMonth,
            weekendDayVsWeekday = ratio,
            topWeekday = topDay,
            // Busiest hour by number of payments: one big rent transfer shouldn't define your day.
            // Time-of-day claims need enough payments with a real time (statement rows have none).
            peakHour = peak,
            lateNightPct = lateNightPct,
            recurringMonthlyPaise = recurringMonthly, recurringCount = recurring.size,
            biggest = spends.sortedByDescending { it.amountPaise }.take(5),
            highlights = emptyList(),
            drills = drills,
        )
        return o.copy(highlights = highlights(o))
    }

    private fun highlights(o: PatternOverview): List<Insight> {
        if (o.isEmpty) return emptyList()
        val out = mutableListOf<Insight>()
        val per = if (o.monthsCovered > 1) " a month" else ""
        val d = o.drills
        if (o.savingsRatePct != null) {
            val s = o.savingsRatePct
            out += Insight(if (s >= 20) "💪" else if (s >= 0) "🙂" else "⚠️",
                if (s >= 0) "You keep $s% of what comes in" else "Spending is ${-s}% more than income",
                "About ${Amounts.format(o.avgMonthlySpendPaise)} out and ${Amounts.format(o.avgMonthlyIncomePaise)} in$per.", d.saved)
        } else out += Insight("💸", "You spend about ${Amounts.format(o.avgMonthlySpendPaise)}$per", "No income seen yet in this period, so no savings rate.", d.spend)
        o.categories.firstOrNull()?.let { out += Insight(it.category.emoji, "${it.category.label} is your biggest category", "${it.pct}% of spending: ${Amounts.format(it.totalPaise)}.", it.drill) }
        o.categories.filter { it.changePct != null && it.totalPaise >= 1000_00 }.maxByOrNull { abs(it.changePct!!) }?.let {
            val c = it.changePct!!
            if (abs(c) >= 25) out += Insight(if (c > 0) "📈" else "📉", "${it.category.label} ${if (c > 0) "rising" else "falling"}: ${if (c > 0) "+" else ""}$c%", "Recent months compared with the months before.",
                it.drill.copy(filter = it.drill.filter.copy(subtitle = "${if (c > 0) "+" else ""}$c% recently · ${it.drill.subtitle}")))
        }
        if (o.smallCount >= 10 && o.smallPerMonthPaise >= 500_00)
            out += Insight("☕", "Small payments add up to ${Amounts.format(o.smallPerMonthPaise)}$per", "${o.smallCount} payments under ₹200 in this period.", d.small)
        o.weekendDayVsWeekday?.let { r ->
            if (r >= 1.3) out += Insight("🎉", "A weekend day costs ${"%.1f".format(r)}× a weekday", "Weekends are where the money goes.", d.weekend!!)
            else if (r <= 0.7) out += Insight("💼", "Weekdays cost more than weekends", "A weekend day is ${(r * 100).roundToInt()}% of a weekday.", d.weekend!!)
        }
        o.peakHour?.let { h -> out += Insight("🕗", "Your busiest time to pay: around ${hourLabel(h)}", if (o.lateNightPct >= 15) "${o.lateNightPct}% happens between 10 pm and 4 am." else "From payments with a known time.",
            if (o.lateNightPct >= 15 && d.lateNight != null) d.lateNight else d.peakHour!!) }
        if (o.recurringCount > 0) out += Insight("🔁", "Fixed commitments: ${Amounts.format(o.recurringMonthlyPaise)} a month", "${o.recurringCount} regular payment${if (o.recurringCount > 1) "s" else ""} (subscriptions, rent, bills).", d.recurring!!)
        o.highestMonth?.let { (m, v) -> if (o.monthsCovered >= 3) out += Insight("📅", "Most expensive month: ${m.month.name.lowercase().replaceFirstChar(Char::uppercase)} ${m.year}", "${Amounts.format(v)}, against an average of ${Amounts.format(o.avgMonthlySpendPaise)}.", d.months.getValue(m)) }
        return out
    }

    private fun hourLabel(h: Int) = when { h == 0 -> "midnight"; h < 12 -> "$h am"; h == 12 -> "noon"; else -> "${h - 12} pm" }
}
