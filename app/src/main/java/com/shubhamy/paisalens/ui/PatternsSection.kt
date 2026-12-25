package com.shubhamy.paisalens.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.shubhamy.paisalens.core.*
import java.time.Instant
import java.time.ZoneId
import java.time.format.TextStyle
import java.util.Locale

/** Period choices for the overview; null = all time. */
val PATTERN_PERIODS = listOf(3 to "3 months", 6 to "6 months", 12 to "12 months", null to "All time")

/** The "Overview" half of Insights: the overall picture across many months. */
fun LazyListScope.patternsOverview(o: PatternOverview, period: Int?, onPeriod: (Int?) -> Unit, open: (Overlay) -> Unit) {
    val drill = { d: DrillDown -> open(Overlay.Drill(d)) }
    val d = o.drills
    item {
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            PATTERN_PERIODS.forEach { (p, label) -> FilterChip(selected = period == p, onClick = { onPeriod(p) }, label = { Text(label) }) }
        }
    }
    if (o.isEmpty) {
        item { EmptyState("No patterns yet", "Add some transactions (SMS, statements or emails) and your patterns appear here.") }
        return
    }
    item {
        val months = if (o.monthsCovered == 1) "this month" else "${monthLabel(o.from)} – ${monthLabel(o.to)}"
        Text(months, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StatTile("Spend / month", Amounts.format(o.avgMonthlySpendPaise), Modifier.weight(1f)) { drill(d.spend) }
            StatTile("Income / month", Amounts.format(o.avgMonthlyIncomePaise), Modifier.weight(1f), accent = MaterialTheme.colorScheme.secondary) { drill(d.income) }
            StatTile("Saved", o.savingsRatePct?.let { "$it%" } ?: "–", Modifier.weight(0.8f),
                accent = if ((o.savingsRatePct ?: 0) < 0) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurface) { drill(d.saved) }
        }
    }
    item {
        SectionTitle("What stands out")
        o.highlights.forEach { h ->
            ListItem(modifier = Modifier.clickable { drill(h.drill) }, leadingContent = { Text(h.emoji, style = MaterialTheme.typography.titleLarge) },
                headlineContent = { Text(h.title, fontWeight = FontWeight.Medium) },
                supportingContent = { Text(h.detail) })
        }
    }
    if (o.monthsCovered > 1) item {
        SectionTitle("Spending by month")
        val bars = o.monthly.takeLast(12)
        ColumnChart(bars.map { (m, v) -> m.month.getDisplayName(TextStyle.NARROW, Locale.ENGLISH) to v }, highlightLast = false) { i -> drill(d.months.getValue(bars[i].first)) }
        Row(Modifier.padding(top = 2.dp)) {
            o.highestMonth?.let { (m, v) -> MonthLink("Highest ${monthLabel(m)} (${Amounts.format(v)})") { drill(d.months.getValue(m)) } }
            o.lowestMonth?.let { (m, v) -> MonthLink("Lowest ${monthLabel(m)} (${Amounts.format(v)})") { drill(d.months.getValue(m)) } }
        }
    }
    item {
        SectionTitle("Where it goes")
        val max = o.categories.firstOrNull()?.totalPaise ?: 1
        o.categories.take(8).forEach { c ->
            val change = c.changePct?.let { if (it > 0) "↑$it%" else if (it < 0) "↓${-it}%" else "steady" }
            BarRow(c.category.label, c.totalPaise, max, categoryColor(c.category), leading = c.category.emoji, sub = listOfNotNull("${c.pct}%", change).joinToString(" · ")) {
                drill(c.drill.copy(filter = c.drill.filter.copy(subtitle = listOfNotNull("${c.pct}% of spending", change?.let { "$it recently" }, c.drill.subtitle).joinToString(" · "))))
            }
        }
        if (o.categories.any { it.changePct != null }) Text("↑↓ recent months against the months before.", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    item { SectionTitle("Top merchants") }
    items(o.merchants) { m ->
        ListItem(modifier = Modifier.clickable { drill(m.drill) }, headlineContent = { Text(m.merchant, fontWeight = FontWeight.Medium) },
            supportingContent = { Text("${m.count} payment${if (m.count > 1) "s" else ""} · about ${Amounts.format(m.avgPaise)} each") },
            trailingContent = { Text(Amounts.format(m.totalPaise), fontWeight = FontWeight.SemiBold) })
    }
    item {
        SectionTitle("Habits")
        habit("Payments", "${o.paymentsPerMonth} a month, ${Amounts.format(o.avgPaymentPaise)} on average") { drill(d.payments) }
        habit("Small payments (under ₹200)", "${o.smallCount} · ${Amounts.format(o.smallPerMonthPaise)} a month") { drill(d.small) }
        o.weekendDayVsWeekday?.let { r -> habit("Weekend day vs weekday", "%.1f×".format(r)) { d.weekend?.let(drill) } }
        o.topWeekday?.let { habit("Biggest day", it.getDisplayName(TextStyle.FULL, Locale.ENGLISH)) { d.topWeekday?.let(drill) } }
        o.peakHour?.let { habit("Busiest time", hourText(it)) { d.peakHour?.let(drill) } }
        if (o.lateNightPct > 0) habit("Late night (10 pm – 4 am)", "${o.lateNightPct}% of timed spending") { d.lateNight?.let(drill) }
        if (o.recurringCount > 0) habit("Fixed commitments", "${Amounts.format(o.recurringMonthlyPaise)} a month (${o.recurringCount})") { d.recurring?.let(drill) }
    }
    if (o.biggest.isNotEmpty()) {
        item { SectionTitle("Biggest payments") }
        items(o.biggest) { t ->
            val day = Instant.ofEpochMilli(t.timestamp).atZone(ZoneId.systemDefault()).format(DAY_FMT)
            ListItem(modifier = Modifier.clickable { open(Overlay.Txn(t.id)) }, leadingContent = { Text(t.category.emoji) }, headlineContent = { Text(t.merchant) }, supportingContent = { Text(day) },
                trailingContent = { Text(Amounts.format(t.amountPaise), fontWeight = FontWeight.SemiBold) })
        }
    }
    item { Spacer(Modifier.height(24.dp)) }
}

@Composable
private fun habit(label: String, value: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Text(value, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
        Icon(Icons.Default.ChevronRight, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun MonthLink(text: String, onClick: () -> Unit) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.clickable(onClick = onClick).padding(top = 6.dp, bottom = 6.dp, end = 12.dp))
}

private fun monthLabel(m: java.time.YearMonth) = "${m.month.getDisplayName(TextStyle.SHORT, Locale.ENGLISH)} ${m.year % 100}"
private fun hourText(h: Int) = when { h == 0 -> "around midnight"; h < 12 -> "around $h am"; h == 12 -> "around noon"; else -> "around ${h - 12} pm" }
