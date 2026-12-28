package com.shubhamy.paisalens.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Savings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.shubhamy.paisalens.core.*
import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneId
import java.time.format.TextStyle
import java.util.Locale

@Composable
fun InsightsScreen(vm: AppViewModel, open: (Overlay) -> Unit) {
    val openBudgets = { open(Overlay.Budgets) }
    val drill = { d: TxnFilter -> open(Overlay.Drill(d)) }
    val views by vm.views.collectAsState()
    val month by vm.month.collectAsState()
    val budgets by vm.budgets.collectAsState()
    val ins = remember { Insights() }
    val inMonth = remember(views, month) { views.filter { ins.monthOf(it.timestamp) == month } }
    val weekday = remember(inMonth) { ins.byWeekday(inMonth) }
    val hours = remember(inMonth) { ins.byHour(inMonth) }
    val recurring = remember(views) { ins.recurring(views) }
    val summary = remember(views, month) { ins.summary(views, month) }
    var sharing by remember { mutableStateOf(false) }
    if (sharing) ShareSheet({ ShareContent.of(summary, it) }) { sharing = false }
    var overview by rememberSaveable { mutableStateOf(true) }
    var period by rememberSaveable { mutableStateOf<Int?>(6) }
    val patterns = remember(views, period) { Patterns().overview(views, java.time.YearMonth.now(), period) }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)) {
        item {
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                SegmentedButton(overview, { overview = true }, SegmentedButtonDefaults.itemShape(0, 2)) { Text("Overview") }
                SegmentedButton(!overview, { overview = false }, SegmentedButtonDefaults.itemShape(1, 2)) { Text("By month") }
            }
        }
        if (overview) { patternsOverview(patterns, period, { period = it }, open); return@LazyColumn }
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { MonthSwitcher(vm) }
                IconButton(onClick = { sharing = true }, enabled = summary.byCategory.isNotEmpty()) { Icon(Icons.Default.Share, "Share this month's spending") }
            }
        }
        item {
            Card(onClick = openBudgets, modifier = Modifier.fillMaxWidth()) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Savings, null)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text("Budgets", fontWeight = FontWeight.SemiBold)
                        Text(if (budgets.isEmpty()) "Set a monthly limit and get an alert at 80%" else "${budgets.size} budget${if (budgets.size > 1) "s" else ""} set",
                            style = MaterialTheme.typography.bodySmall)
                    }
                    Icon(Icons.Default.ChevronRight, null)
                }
            }
        }
        if (budgets.isNotEmpty()) item {
            budgets.forEach { b ->
                val cat = if (b.key == "ALL") null else runCatching { Category.valueOf(b.key) }.getOrNull()
                val spent = if (cat == null) summary.netSpentPaise else summary.byCategory.firstOrNull { it.first == cat }?.second ?: 0
                val pct = (spent.toFloat() / b.monthlyPaise).coerceIn(0f, 1f)
                val d = if (cat == null) summary.spentDrill.let { it.copy(title = "Overall budget") } else summary.categoryDrill(cat)
                Column(Modifier.fillMaxWidth().clickable { drill(d.copy(subtitle = "${d.subtitle} · budget ${Amounts.format(b.monthlyPaise)}")) }.padding(vertical = 6.dp)) {
                    Row { Text((cat?.let { "${it.emoji} ${it.label}" } ?: "Overall"), Modifier.weight(1f)); Text("${Amounts.format(spent)} / ${Amounts.format(b.monthlyPaise)}", style = MaterialTheme.typography.bodySmall) }
                    LinearProgressIndicator(progress = { pct }, Modifier.fillMaxWidth().padding(top = 4.dp),
                        color = if (pct >= 1f) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary)
                }
            }
        }
        item {
            SectionTitle("By day of week")
            val days = DayOfWeek.entries
            ColumnChart(days.map { it.getDisplayName(TextStyle.SHORT, Locale.ENGLISH).take(2) to (weekday[it] ?: 0) }, highlightLast = false) { i -> drill(ins.weekdayDrill(month, days[i])) }
        }
        item {
            SectionTitle("By time of day")
            val values = ins.bucketTotals(hours)
            val max = values.maxOf { it.second }
            if (max == 0L) Text("Not enough timed payments yet. Statement rows have no time of day.", style = MaterialTheme.typography.bodySmall)
            else values.forEach { (b, v) ->
                BarRow(b.label, v, max, Brand.Series[2], sub = "${TxnFilter.hourLabel(b.fromHour)}–${TxnFilter.hourLabel(b.toHour)}") { drill(ins.hourDrill(month, b.fromHour, b.toHour, b.label)) }
            }
        }
        item { SectionTitle("Regular payments & subscriptions") }
        if (recurring.isEmpty()) item { Text("None found yet. They show up after a payment repeats at a steady interval.", style = MaterialTheme.typography.bodySmall) }
        items(recurring) { r ->
            val next = Instant.ofEpochMilli(r.nextExpected).atZone(ZoneId.systemDefault()).format(DAY_FMT)
            ListItem(
                modifier = Modifier.clickable { drill(TxnFilter.merchant(r.merchant, "${every(r.intervalDays)} · seen ${r.occurrences}× at about ${Amounts.format(r.typicalPaise)} · all payments")) },
                headlineContent = { Text(r.merchant, fontWeight = FontWeight.Medium) },
                supportingContent = { Text("${every(r.intervalDays)} · seen ${r.occurrences}× · next around $next") },
                trailingContent = { Text(Amounts.format(r.typicalPaise), fontWeight = FontWeight.SemiBold) },
            )
        }
        item { Spacer(Modifier.height(24.dp)) }
    }
}

private fun every(days: Int) = when (days) { 7 -> "Weekly"; 14 -> "Every 2 weeks"; 30 -> "Monthly"; 91 -> "Quarterly"; 365 -> "Yearly"; else -> "Every $days days" }

@Composable
fun BudgetsScreen(vm: AppViewModel) {
    val budgets by vm.budgets.collectAsState()
    val current = remember(budgets) { budgets.associate { it.key to it.monthlyPaise } }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp)) {
        item {
            Text("Monthly limits. You'll get a notification at 80% and 100%; it's calculated on this phone.", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        item { BudgetField("Overall", current["ALL"]) { vm.setBudget(null, it) } }
        items(Category.entries.filter { it.isSpending }) { c -> BudgetField("${c.emoji} ${c.label}", current[c.name]) { vm.setBudget(c, it) } }
    }
}

@Composable
private fun BudgetField(label: String, paise: Long?, onSave: (Long?) -> Unit) {
    var text by remember(paise) { mutableStateOf(paise?.let { (it / 100).toString() } ?: "") }
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        OutlinedTextField(text, { text = it.filter(Char::isDigit).take(9) }, Modifier.width(140.dp), prefix = { Text("₹") }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
        val changed = text != (paise?.let { (it / 100).toString() } ?: "")
        TextButton(enabled = changed, onClick = { onSave(text.toLongOrNull()?.times(100)) }) { Text("Save") }
    }
}
