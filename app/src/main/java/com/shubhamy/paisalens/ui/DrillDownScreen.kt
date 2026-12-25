package com.shubhamy.paisalens.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.shubhamy.paisalens.core.*
import com.shubhamy.paisalens.data.TxnEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.YearMonth

/** A drill-down's rows, ready to show (computed off the main thread). */
private class DrillPage(val result: DrillResult, val grouped: Map<LocalDate, List<TxnEntity>>, val ids: List<Long>)

/** The transactions behind a tapped number: header with the same total, breakdown chips, day-grouped list. */
@Composable
fun DrillDownScreen(vm: AppViewModel, drill: TxnFilter, open: (Overlay) -> Unit) {
    val views by vm.views.collectAsState()
    val txns by vm.txns.collectAsState()
    val page by produceState<DrillPage?>(null, views, txns, drill) {
        value = withContext(Dispatchers.Default) {
            val r = drill.run(views)
            val byId = txns.associateBy { it.id }
            // A row deleted a moment ago may still be in views: skip it.
            val rows = r.rows.mapNotNull { byId[it.id] }
            DrillPage(r, groupByDay(rows), rows.map { it.id })
        }
    }
    // Created before the list so a restored scroll position survives until the rows are ready.
    val listState = rememberLazyListState()
    var selected by rememberSaveable { mutableStateOf(setOf<Long>()) }
    var confirmDelete by remember { mutableStateOf(false) }
    val p = page
    val visibleSelected = remember(selected, p) { p?.ids?.filter { it in selected } ?: emptyList() }
    val selecting = selected.isNotEmpty()
    BackHandler(enabled = selecting) { selected = emptySet() }

    if (p == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        return
    }
    val r = p.result
    Column(Modifier.fillMaxSize()) {
        if (selecting) SelectionBar(visibleSelected.size, onCancel = { selected = emptySet() }, onAll = { selected = p.ids.toSet() }) { confirmDelete = true }
        LazyColumn(Modifier.fillMaxSize(), state = listState, contentPadding = PaddingValues(bottom = 24.dp)) {
            item(key = "header") { DrillHeader(r) }
            if (r.chips.isNotEmpty()) item(key = "chips") {
                LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 4.dp)) {
                    items(r.chips) { c ->
                        AssistChip(onClick = { open(Overlay.Drill(c.drill)) },
                            label = { Text("${c.label} · ${rupees(c.paise)}", maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 240.dp)) })
                    }
                }
            }
            if (r.rows.isEmpty()) item(key = "empty") { EmptyState("Nothing here", "No transactions match any more. They may have been deleted, excluded or moved to another category.") }
            txnDays(p.grouped, if (selecting) selected else null, onLongClick = { selected = selected + it }) { id ->
                if (selecting) selected = if (id in selected) selected - id else selected + id else open(Overlay.Txn(id))
            }
        }
    }
    if (confirmDelete) DeleteTxnDialog(visibleSelected.size, onConfirm = { vm.deleteTxns(visibleSelected); selected = emptySet() }) { confirmDelete = false }
}

@Composable
private fun DrillHeader(r: DrillResult) {
    val d = r.drill
    Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.primaryContainer, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Column(Modifier.padding(20.dp)) {
            if (d.subtitle.isNotBlank()) Text(d.subtitle, style = MaterialTheme.typography.labelLarge)
            val notCounted = r.rows.size - r.countedCount
            val count = "${r.countedCount} transaction${if (r.countedCount == 1) "" else "s"}"
            if (d.basis == Basis.FLOW || d.basis == Basis.ALL) {
                // Labelled so the net isn't read as an account's balance.
                Text((if (r.totalPaise > 0) "+" else if (r.totalPaise < 0) "−" else "") + Amounts.format(kotlin.math.abs(r.totalPaise)),
                    style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.Bold)
                Text("${d.basis.label} · in ${Amounts.format(r.inPaise)}, out ${Amounts.format(r.outPaise)}", style = MaterialTheme.typography.bodyMedium)
                Text(count + if (notCounted > 0) " · $notCounted more not counted (excluded or failed)" else "", style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.7f))
            } else {
                Text(Amounts.format(r.totalPaise), style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.Bold)
                if (d.basis == Basis.NET_SPEND && r.inPaise > 0)
                    Text("${Amounts.format(r.outPaise)} spent − ${Amounts.format(r.inPaise)} refunds", style = MaterialTheme.typography.bodyMedium)
                Text("${d.basis.label} · $count", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.7f))
            }
        }
    }
}

/**
 * Debug screenshots: `-e PLOpen drill:<what>` on the demo launch, resolved once data is loaded
 * through the same summary code the screens use. Returns null for an unknown key.
 */
fun demoDrill(key: String, views: List<TxnView>, money: MoneySnapshot, month: YearMonth = YearMonth.now()): TxnFilter? {
    val ins = Insights()
    val s = ins.summary(views, month)
    val parts = key.split(":")
    fun n(i: Int) = parts.getOrNull(i)?.toIntOrNull() ?: 0
    val o by lazy { Patterns().overview(views, month, 6) }
    return when (parts[0]) {
        "hero" -> s.spentDrill
        "income" -> s.incomeDrill
        "refunds" -> s.refundsDrill
        "count" -> s.countDrill
        "cat" -> s.byCategory.getOrNull(n(1))?.let { s.categoryDrill(it.first) }
        "merchant" -> s.topMerchants.getOrNull(n(1))?.let { s.merchantDrill(it.first) }
        "trend" -> ins.trend(views, month, 6).getOrNull(n(1))?.let { TxnFilter.spent(it.first) }
        "insight" -> ins.insights(views, month).getOrNull(n(1))?.drill
        "weekday" -> ins.weekdayDrill(month, java.time.DayOfWeek.of(n(1).coerceIn(1, 7)))
        "hour" -> Insights.TIME_BUCKETS.getOrNull(n(1))?.let { ins.hourDrill(month, it.fromHour, it.toHour, it.label) }
        "recurring" -> ins.recurring(views).getOrNull(n(1))?.let { TxnFilter.merchant(it.merchant) }
        "account" -> (money.balances.accounts + money.balances.mealCards).firstOrNull { it.last4 == parts.getOrNull(1) }?.drill
        "upcoming" -> money.upcoming.filter { !it.isCard }.getOrNull(n(1))?.drill
        "cardcycle" -> money.cards.firstOrNull { it.last4 == parts.getOrNull(1) }?.cycleDrill
        "pattern" -> when (parts.getOrNull(1)) {
            "spend" -> o.drills.spend; "income" -> o.drills.income; "saved" -> o.drills.saved
            "month" -> o.monthly.getOrNull(n(2))?.let { o.drills.months[it.first] }
            "cat" -> o.categories.getOrNull(n(2))?.drill
            "merchant" -> o.merchants.getOrNull(n(2))?.drill
            "highlight" -> o.highlights.getOrNull(n(2))?.drill
            "payments" -> o.drills.payments; "small" -> o.drills.small; "weekend" -> o.drills.weekend
            "topday" -> o.drills.topWeekday; "peak" -> o.drills.peakHour; "late" -> o.drills.lateNight; "fixed" -> o.drills.recurring
            else -> null
        }
        else -> null
    }
}
