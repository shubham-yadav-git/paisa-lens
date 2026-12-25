package com.shubhamy.paisalens.core

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlin.math.abs

enum class UpcomingGroup(val label: String) { THIS_WEEK("This week"), LATER_THIS_MONTH("Later this month"), NEXT_MONTH("Next month") }

data class PriceChange(val fromPaise: Long, val toPaise: Long) {
    val up get() = toPaise > fromPaise
    val label get() = "Price went ${if (up) "up" else "down"} ${Amounts.format(fromPaise / 100 * 100)} → ${Amounts.format(toPaise / 100 * 100)}"
}

data class UpcomingItem(
    val title: String,
    val amountPaise: Long,
    val date: LocalDate,
    val group: UpcomingGroup,
    val overdue: Boolean,
    /** Set for a credit-card bill. */
    val cardLast4: String? = null,
    /** Set for a recurring payment. */
    val intervalDays: Int? = null,
    val priceChange: PriceChange? = null,
) {
    val isCard get() = cardLast4 != null
    /** Past payments to this merchant; null for a card bill (its card detail lists them). */
    val drill get() = if (cardLast4 != null) null else DrillDown.merchant(title, "Past payments · about ${Amounts.format(amountPaise)} expected ${date.format(java.time.format.DateTimeFormatter.ofPattern("d MMM", java.util.Locale.ENGLISH))}")
    /** Stable id for reminders. */
    val key get() = if (cardLast4 != null) "card|$cardLast4|$date" else "bill|${Similarity.key(title)}|$date"
}

/** Upcoming bills and subscriptions from recurring payments and card statements. Mirrored in Upcoming.swift. */
object Upcoming {
    const val WINDOW_DAYS = 35L
    const val OVERDUE_DAYS = 7L
    private const val DAY = 86_400_000L

    fun build(recurring: List<Recurring>, txns: List<TxnView>, cards: List<CardSummary>, today: LocalDate, zone: ZoneId = ZoneId.systemDefault()): List<UpcomingItem> {
        val out = mutableListOf<UpcomingItem>()
        for (r in recurring) {
            val (latest, prev, last) = latestOccurrence(r, txns)
            val next = Instant.ofEpochMilli(last + r.intervalDays * DAY).atZone(zone).toLocalDate()
            if (!inWindow(next, today)) continue
            out += UpcomingItem(r.merchant, latest, next, group(next, today), next < today,
                intervalDays = r.intervalDays, priceChange = prev?.let { priceChange(it, latest) })
        }
        for (c in cards) {
            val due = c.statement?.dueDate ?: continue
            if (c.remainingPaise <= 0 || !inWindow(due, today)) continue
            out += UpcomingItem("${c.issuer} card bill", c.remainingPaise, due, group(due, today), due < today, cardLast4 = c.last4)
        }
        return out.sortedWith(compareBy<UpcomingItem> { it.date }.thenByDescending { it.amountPaise })
    }

    fun inWindow(date: LocalDate, today: LocalDate) = !date.isBefore(today.minusDays(OVERDUE_DAYS)) && !date.isAfter(today.plusDays(WINDOW_DAYS))

    /** This week = overdue or within the next 7 days; then the rest of this month; then later. */
    fun group(date: LocalDate, today: LocalDate): UpcomingGroup = when {
        date.isBefore(today.plusDays(7)) -> UpcomingGroup.THIS_WEEK
        date.year == today.year && date.month == today.month -> UpcomingGroup.LATER_THIS_MONTH
        else -> UpcomingGroup.NEXT_MONTH
    }

    /** Flag a change of at least 5% and at least ₹10 between the last two payments. */
    fun priceChange(previousPaise: Long, latestPaise: Long): PriceChange? {
        val diff = abs(latestPaise - previousPaise)
        if (previousPaise <= 0 || diff < 10_00 || diff * 100 < previousPaise * 5) return null
        return PriceChange(previousPaise, latestPaise)
    }

    /**
     * (latest amount, previous amount, latest timestamp) for a recurring payment. [Insights.recurring]
     * keeps only amounts near the median, so a price rise of more than 10% is dropped there; payments
     * to the same merchant that keep the beat after its last one are taken as the newer price.
     */
    internal fun latestOccurrence(r: Recurring, txns: List<TxnView>): Triple<Long, Long?, Long> {
        val key = Similarity.key(r.merchant)
        val same = txns.filter { it.isSpend && Similarity.key(it.merchant) == key }.sortedBy { it.timestamp }
        // The occurrences recurring() counted: within 10% of the typical amount.
        val similar = same.filter { it.timestamp <= r.lastTimestamp && abs(it.amountPaise - r.typicalPaise) <= r.typicalPaise / 10 }
        val tolerance = if (r.intervalDays <= 14) 1.5 else r.intervalDays * 0.2
        var anchor = r.lastTimestamp
        var latest = similar.lastOrNull()?.amountPaise ?: r.typicalPaise
        var prev = similar.dropLast(1).lastOrNull()?.amountPaise
        for (t in same.filter { it.timestamp > r.lastTimestamp }) {
            val gap = (t.timestamp - anchor) / DAY.toDouble()
            // On the beat and a plausible new price (not a one-off order from the same shop).
            val plausible = t.amountPaise in (latest / 2)..(latest * 2)
            if (abs(gap - r.intervalDays) <= tolerance && plausible) { prev = latest; latest = t.amountPaise; anchor = t.timestamp }
        }
        return Triple(latest, prev, anchor)
    }

    /** "3 bills due this week · ₹2,348", else "5 bills in the next 35 days · ₹X"; null when nothing is coming. */
    fun headline(items: List<UpcomingItem>): String? {
        if (items.isEmpty()) return null
        val week = items.filter { it.group == UpcomingGroup.THIS_WEEK }
        fun bills(n: Int) = "$n bill${if (n > 1) "s" else ""}"
        fun total(l: List<UpcomingItem>) = Amounts.format(l.sumOf { it.amountPaise } / 100 * 100)
        return if (week.isNotEmpty()) "${bills(week.size)} due this week · ${total(week)}"
            else "${bills(items.size)} in the next $WINDOW_DAYS days · ${total(items)}"
    }
}

data class BillReminder(val key: String, val title: String, val text: String)

/** Which reminders to show today. The caller drops keys it has already shown. Mirrored on iOS. */
object BillReminders {
    const val MIN_RECURRING_PAISE = 100_00L

    /** [dismissed]: skipped / not-a-bill / hidden cards get no reminder ([upcoming] is already filtered). */
    fun due(cards: List<CardSummary>, upcoming: List<UpcomingItem>, today: LocalDate, dismissed: Dismissals.Active = Dismissals.Active.NONE): List<BillReminder> {
        val out = mutableListOf<BillReminder>()
        for (c in cards) {
            val due = c.statement?.dueDate ?: continue
            if (dismissed.silencesCard(c.last4, due)) continue
            if (c.state != CardPayState.DUE && c.state != CardPayState.PARTLY_PAID) continue
            val days = ChronoUnit.DAYS.between(today, due)
            // 3 days and 1 day before; a missed day still gets the next stage.
            val stage = when (days) { in 2L..3L -> 3; in 0L..1L -> 1; else -> continue }
            val whenText = when (days) { 0L -> "today"; 1L -> "tomorrow"; else -> "in $days days" }
            out += BillReminder("card|${c.last4}|$due|$stage", "${c.title} bill due $whenText",
                "${Amounts.format(c.remainingPaise)} to pay" + (c.statement?.minDuePaise?.takeIf { it > 0 }?.let { " · minimum ${Amounts.format(it)}" } ?: ""))
        }
        for (u in upcoming) {
            if (dismissed.hides(u)) continue
            if (u.isCard || u.amountPaise < MIN_RECURRING_PAISE) continue
            val days = ChronoUnit.DAYS.between(today, u.date)
            if (days !in 0L..1L) continue
            out += BillReminder(u.key, "${u.title} expected ${if (days == 0L) "today" else "tomorrow"}", "About ${Amounts.format(u.amountPaise)}")
        }
        return out
    }
}
