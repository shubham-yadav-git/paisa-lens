package com.shubhamy.paisalens.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.shubhamy.paisalens.core.*
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/** Whole rupees for overview figures (balances, dues); detail screens show paise. */
fun rupees(paise: Long): String = Amounts.format(paise / 100 * 100)

@Composable
fun CardSummary.statusColor(): Color = when (state) {
    CardPayState.PAID -> MaterialTheme.colorScheme.secondary
    CardPayState.OVERDUE -> MaterialTheme.colorScheme.error
    CardPayState.DUE -> if ((daysLeft ?: 99) <= 3) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant
    CardPayState.PARTLY_PAID -> MaterialTheme.colorScheme.tertiary
    CardPayState.NO_STATEMENT -> MaterialTheme.colorScheme.onSurfaceVariant
}

fun CardSummary.statusText(): String = when (state) {
    CardPayState.PAID -> "Paid"
    CardPayState.PARTLY_PAID -> "Partly paid ${rupees(paidPaise)}"
    CardPayState.NO_STATEMENT -> "No statement yet"
    CardPayState.OVERDUE -> "Overdue by ${-(daysLeft ?: 0)} day${if (daysLeft == -1L) "" else "s"}"
    CardPayState.DUE -> when (daysLeft) { null -> "Due"; 0L -> "Due today"; 1L -> "Due tomorrow"; else -> "Due in $daysLeft days" }
}

private fun relativeDay(date: LocalDate, today: LocalDate = LocalDate.now()): String {
    val d = ChronoUnit.DAYS.between(today, date)
    return when {
        d == 0L -> "today"; d == 1L -> "tomorrow"; d == -1L -> "yesterday"
        d < 0 -> "${-d} days ago"; else -> "in $d days"
    }
}

private fun every(days: Int?) = when (days) { 7 -> "Weekly"; 14 -> "Every 2 weeks"; 30 -> "Monthly"; 91 -> "Quarterly"; 365 -> "Yearly"; null -> null; else -> "Every $days days" }

@Composable
internal fun RoundIcon(icon: ImageVector, tint: Color = MaterialTheme.colorScheme.primary) {
    Box(Modifier.size(36.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainerHigh), contentAlignment = Alignment.Center) {
        Icon(icon, null, Modifier.size(20.dp), tint = tint)
    }
}

/** A tappable rounded panel with a title row, matching the stat tiles. */
@Composable
private fun Panel(title: String, icon: ImageVector, onClick: () -> Unit, trailing: String? = null, content: @Composable ColumnScope.() -> Unit) {
    Surface(onClick = onClick, shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainer, modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(icon, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(10.dp))
                Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                if (trailing != null) Text(trailing, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Icon(Icons.Default.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            content()
        }
    }
}

@Composable
private fun PanelRow(label: String, sub: String?, value: String, valueColor: Color = MaterialTheme.colorScheme.onSurface, subColor: Color = MaterialTheme.colorScheme.onSurfaceVariant) {
    Row(Modifier.fillMaxWidth().padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (sub != null) Text(sub, style = MaterialTheme.typography.labelSmall, color = subColor, maxLines = 1)
        }
        Text(value, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, color = valueColor)
    }
}

/** Upcoming, Balances and Credit cards panels on Home. */
fun LazyListScope.moneyPanels(money: MoneySnapshot, open: (Overlay) -> Unit) {
    if (money.upcoming.isNotEmpty()) item {
        val headline = Upcoming.headline(money.upcoming)
        val next = money.upcoming.first()
        Card(onClick = { open(Overlay.Upcoming) }, modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
            Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Event, null)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(headline ?: "Upcoming bills", fontWeight = FontWeight.SemiBold)
                    Text("Next: ${next.title}, ${relativeDay(next.date)}", style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Icon(Icons.Default.ChevronRight, null)
            }
        }
    } else if (money.hiddenUpcoming.isNotEmpty()) item {
        // Everything coming up is dismissed: keep a way back to the hidden list.
        Panel("Upcoming", Icons.Default.Event, onClick = { open(Overlay.Upcoming) }) { HiddenNote(money.hiddenUpcoming.size, "item") }
    }
    val b = money.balances
    // Kept while only hidden accounts are left, so they can be shown again.
    if (!b.isEmpty || money.hiddenAccounts.isNotEmpty()) item {
        Panel("Balances", Icons.Default.AccountBalance, onClick = { open(Overlay.Balances) },
            trailing = if (b.accounts.isNotEmpty()) rupees(b.bankTotalPaise) else null) {
            (b.accounts.take(3) + b.mealCards.take(1)).forEach { a ->
                Box(Modifier.clickable { open(Overlay.Drill(a.drill)) }) { PanelRow("${if (a.isMealCard && a.name == "${a.bank} ••${a.last4}") "Meal card · " else ""}${a.name}", "as of ${Balances.age(a.asOf, System.currentTimeMillis())}", rupees(a.balancePaise)) }
            }
            if (b.isEmpty) HiddenNote(money.hiddenAccounts.size, "account")
            b.netWorthPaise?.let { nw ->
                HorizontalDivider(Modifier.padding(top = 12.dp), color = MaterialTheme.colorScheme.outlineVariant)
                PanelRow("Net worth", "Bank balances minus card dues (from your SMS)", rupees(nw), valueColor = if (nw < 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
            }
        }
    }
    if (money.cards.isNotEmpty() || money.hiddenCards.isNotEmpty()) item {
        Panel("Credit cards", Icons.Default.CreditCard, onClick = { open(Overlay.Cards) }) {
            if (money.cards.isEmpty()) HiddenNote(money.hiddenCards.size, "card")
            money.cards.take(3).forEach { c ->
                Box(Modifier.clickable { open(Overlay.Card(c.last4)) }) {
                    PanelRow(c.title, c.statusText(), if (c.remainingPaise > 0) rupees(c.remainingPaise) else rupees(c.cycleSpendPaise).let { "$it spent" },
                        subColor = c.statusColor())
                }
            }
        }
    }
}

@Composable
private fun HiddenNote(n: Int, what: String) {
    Text("$n $what${if (n > 1) "s" else ""} hidden", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 8.dp))
}

@Composable
fun BalancesScreen(vm: AppViewModel, open: (Overlay) -> Unit) {
    val money by vm.money.collectAsState()
    val b = money.balances
    val now = remember { System.currentTimeMillis() }
    val hidden = money.hiddenAccounts.map { HiddenRow(it.key, it.title) }
    val book = LocalAccountBook.current
    val marks by vm.reconciliations.collectAsState()
    val cleared by vm.clearedMarks.collectAsState()
    val imports by vm.statementImports.collectAsState()
    var reconcileKey by remember { mutableStateOf<String?>(null) }
    fun keyOf(a: AccountBalance) = book.find(a.last4)?.key ?: AccountSetting.keyOf(a.last4)
    reconcileKey?.let { k -> ReconcilePickDialog(k, imports, onDismiss = { reconcileKey = null }) { reconcileKey = null; open(it) } }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)) {
        item(key = "manage") {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = { open(Overlay.Accounts) }) { Icon(Icons.Default.ManageAccounts, null); Spacer(Modifier.width(6.dp)); Text("My accounts") }
            }
        }
        if (b.isEmpty) {
            item {
                EmptyState("No balances yet", "Balances show up when a bank SMS mentions what's left in the account (\"Avl Bal\").")
                HiddenItemsRow("Hidden accounts", hidden, vm::showAgain)
            }
            return@LazyColumn
        }
        b.netWorthPaise?.let { nw ->
            item {
                Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.primaryContainer, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(20.dp)) {
                        Text("Net worth", style = MaterialTheme.typography.labelLarge)
                        Text(rupees(nw), style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.Bold)
                        Text("Bank balances minus card dues (from your SMS)", style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.7f))
                    }
                }
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    StatTile("In the bank", rupees(b.bankTotalPaise), Modifier.weight(1f), accent = MaterialTheme.colorScheme.secondary)
                    StatTile("Card dues", rupees(b.cardDuesPaise), Modifier.weight(1f), accent = if (b.cardDuesPaise > 0) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurface)
                }
            }
        }
        if (b.accounts.isNotEmpty()) {
            item { SectionTitle("Bank accounts") }
            items(b.accounts, key = { it.last4 }) { a -> BalanceRow(a, now, reconciledLine(keyOf(a), marks, cleared), { reconcileKey = keyOf(a) }, { open(Overlay.Drill(a.drill)) }) { vm.hideAccount(a.last4) } }
        }
        if (b.mealCards.isNotEmpty()) {
            item { SectionTitle("Wallets & meal cards") }
            items(b.mealCards, key = { it.last4 }) { a -> BalanceRow(a, now, reconciledLine(keyOf(a), marks, cleared), { reconcileKey = keyOf(a) }, { open(Overlay.Drill(a.drill)) }) { vm.hideAccount(a.last4) } }
        }
        item(key = "footer") {
            Text(buildString {
                append("The newest balance quoted in each account's SMS. ")
                if (b.staleCount > 0) append("${b.staleCount} account${if (b.staleCount > 1) "s" else ""} with no balance in the last ${Balances.STALE_DAYS} days ${if (b.staleCount > 1) "are" else "is"} hidden. ")
                append("Wallets and meal cards aren't counted in net worth; neither are accounts marked \"Not mine\". A linked debit card counts under its account.")
                if (hidden.isNotEmpty()) append(" Hidden accounts aren't counted either.")
            }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = 16.dp))
            HiddenItemsRow("Hidden accounts", hidden, vm::showAgain)
        }
    }
}

@Composable
private fun BalanceRow(a: AccountBalance, now: Long, reconciled: String?, onReconcile: () -> Unit, onOpen: () -> Unit, onHide: () -> Unit) {
    ListItem(
        modifier = Modifier.clickable(onClickLabel = "Show transactions", onClick = onOpen),
        leadingContent = { RoundIcon(if (a.isMealCard) Icons.Default.Restaurant else Icons.Default.AccountBalance) },
        headlineContent = { Text(a.name, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        overlineContent = if (a.name != "${a.bank} ••${a.last4}") { { Text("${a.bank} ••${a.last4}") } } else null,
        supportingContent = {
            Column {
                Text("as of ${Balances.age(a.asOf, now)}")
                reconciled?.let { Text(it, style = MaterialTheme.typography.labelMedium, color = if (it.startsWith("✓")) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.tertiary) }
            }
        },
        trailingContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(rupees(a.balancePaise), fontWeight = FontWeight.SemiBold)
                OverflowMenu(listOf(MenuAction("Reconcile", Icons.Default.FactCheck, onReconcile), MenuAction("Hide this account", Icons.Default.VisibilityOff, onHide)))
            }
        },
    )
}

@Composable
fun CardsScreen(vm: AppViewModel, open: (Overlay) -> Unit) {
    val money by vm.money.collectAsState()
    val hidden = money.hiddenCards.map { HiddenRow(it.key, it.title) }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)) {
        if (money.cards.isEmpty()) {
            item {
                EmptyState("No credit cards yet", "Cards show up from their statement and spend SMS (\"Total due\", \"Avl Lmt\").")
                HiddenItemsRow("Hidden cards", hidden, vm::showAgain)
            }
            return@LazyColumn
        }
        items(money.cards, key = { it.last4 }) { c ->
            ListItem(
                modifier = Modifier.clickable { open(Overlay.Card(c.last4)) },
                leadingContent = { RoundIcon(Icons.Default.CreditCard, c.statusColor()) },
                headlineContent = { Text(c.title, fontWeight = FontWeight.Medium) },
                supportingContent = {
                    Column {
                        Text(c.statusText(), color = c.statusColor())
                        c.statement?.dueDate?.takeIf { c.remainingPaise > 0 }?.let { Text(it.format(DAY_FMT), color = c.statusColor()) }
                    }
                },
                trailingContent = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(horizontalAlignment = Alignment.End) {
                            Text(rupees(if (c.remainingPaise > 0) c.remainingPaise else c.totalDuePaise), fontWeight = FontWeight.SemiBold)
                            Text("${rupees(c.cycleSpendPaise)} this cycle", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        OverflowMenu(listOf(MenuAction("Hide this card", Icons.Default.VisibilityOff) { vm.hideCard(c.last4) }))
                    }
                },
            )
        }
        item(key = "footer") {
            Text("Read from each card's statement and spend SMS on this phone. A card counts as paid once a bill payment of the full amount shows up after the statement.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = 16.dp))
            HiddenItemsRow("Hidden cards", hidden, vm::showAgain)
        }
    }
}

@Composable
fun CardDetailScreen(vm: AppViewModel, last4: String, open: (Overlay) -> Unit, close: () -> Unit) {
    val money by vm.money.collectAsState()
    val txns by vm.txns.collectAsState()
    val c = money.cards.firstOrNull { it.last4 == last4 }
    if (c == null) { EmptyState("Card not found", "No SMS for this card is stored any more."); return }
    val onCard = remember(txns, last4) { txns.filter { it.accountLast4 == last4 }.take(30) }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)) {
        item {
            Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.primaryContainer, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(20.dp)) {
                    if (c.nickname != null) Text(c.fullTitle, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text("Latest statement", style = MaterialTheme.typography.labelLarge)
                    val st = c.statement
                    if (st == null) {
                        Text("No statement yet", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                    } else {
                        Text(if (c.remainingPaise > 0) Amounts.format(c.remainingPaise) else Amounts.format(st.amountPaise),
                            style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.Bold)
                        Text(if (c.remainingPaise > 0 && c.state == CardPayState.PARTLY_PAID) "left to pay of ${Amounts.format(st.amountPaise)}" else "total due",
                            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.7f))
                    }
                    Spacer(Modifier.height(8.dp))
                    // "Paid" / "Partly paid": the bill payments counted.
                    Surface(onClick = { if (c.paidPaise > 0) open(Overlay.Drill(c.paidDrill)) }, enabled = c.paidPaise > 0, shape = RoundedCornerShape(50), color = MaterialTheme.colorScheme.surface.copy(alpha = 0.7f)) {
                        Text(c.statusText(), Modifier.padding(horizontal = 10.dp, vertical = 4.dp), style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold, color = c.statusColor())
                    }
                }
            }
        }
        c.statement?.let { st ->
            item {
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    StatTile("Minimum due", st.minDuePaise?.let(Amounts::format) ?: "–", Modifier.weight(1f))
                    StatTile("Due date", st.dueDate?.format(DAY_FMT) ?: "–", Modifier.weight(1f),
                        accent = if (c.remainingPaise > 0 && (c.daysLeft ?: 99) <= 3) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurface)
                }
            }
        }
        item {
            SectionTitle("This cycle")
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                StatTile(if (c.statement != null) "Spent since statement" else "Spent, last 30 days", Amounts.format(c.cycleSpendPaise), Modifier.weight(1f)) { open(Overlay.Drill(c.cycleDrill)) }
                c.availableLimitPaise?.let { StatTile("Available limit", rupees(it), Modifier.weight(1f), accent = MaterialTheme.colorScheme.secondary) }
            }
            c.utilisation?.let { u ->
                Column(Modifier.padding(top = 14.dp)) {
                    Row {
                        Text("Limit used", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                        Text("${(u * 100).toInt()}% of ${rupees(c.creditLimitPaise ?: 0)}", style = MaterialTheme.typography.bodySmall)
                    }
                    LinearProgressIndicator(progress = { u.toFloat() }, Modifier.fillMaxWidth().padding(top = 6.dp),
                        color = if (u >= 0.3) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary)
                    Text(if (u >= 0.3) "Above 30% of the limit; lenders like to see it lower." else "Below 30% of the limit.",
                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
                }
            }
        }
        if (onCard.isNotEmpty()) {
            item { SectionTitle("On this card", trailing = { TextButton(onClick = { open(Overlay.Drill(TxnFilter.account(last4, c.title))) }) { Text("See all") } }) }
            onCard.groupBy { java.time.Instant.ofEpochMilli(it.timestamp).atZone(java.time.ZoneId.systemDefault()).toLocalDate() }.forEach { (day, list) ->
                item(key = "d$day") {
                    Text(day.format(DAY_FMT), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 8.dp, bottom = 2.dp))
                }
                items(list, key = { it.id }) { t -> TxnRow(t) { open(Overlay.Txn(t.id)) } }
            }
        }
        item {
            OutlinedButton(onClick = { vm.hideCard(last4); close() }, modifier = Modifier.fillMaxWidth().padding(top = 20.dp)) {
                Icon(Icons.Default.VisibilityOff, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("Hide this card")
            }
            Text("Hidden cards leave Credit cards, net worth, Upcoming and reminders. Their SMS stay; show it again from Credit cards.",
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp))
        }
        item { Spacer(Modifier.height(24.dp)) }
    }
}

@Composable
fun UpcomingScreen(vm: AppViewModel, open: (Overlay) -> Unit) {
    val money by vm.money.collectAsState()
    val today = remember { LocalDate.now() }
    val hidden = money.hiddenUpcoming.map { HiddenRow(it.dismissal.key, it.title, it.detail) }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)) {
        if (money.upcoming.isEmpty()) {
            item {
                EmptyState("Nothing coming up", "Regular payments and card due dates for the next ${Upcoming.WINDOW_DAYS} days show up here.")
                HiddenItemsRow("Hidden items", hidden, vm::showAgain)
            }
            return@LazyColumn
        }
        money.upcoming.groupBy { it.group }.toSortedMap().forEach { (g, list) ->
            item(key = g.name) { SectionTitle(g.label, trailing = { Text(rupees(list.sumOf { it.amountPaise }), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant) }) }
            items(list, key = { it.key }) { u ->
                ListItem(
                    modifier = Modifier.clickable { if (u.cardLast4 != null) open(Overlay.Card(u.cardLast4)) else u.drill?.let { open(Overlay.Drill(it)) } },
                    leadingContent = { RoundIcon(if (u.isCard) Icons.Default.CreditCard else Icons.Default.Autorenew, if (u.overdue) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary) },
                    headlineContent = { Text(u.title, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    supportingContent = {
                        Column {
                            Text(u.date.format(DAY_FMT) + " · " + (if (u.overdue) "expected ${relativeDay(u.date, today)}" else relativeDay(u.date, today)),
                                color = if (u.overdue) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant)
                            every(u.intervalDays)?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                            u.priceChange?.let { Text(it.label, color = if (it.up) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.secondary, fontWeight = FontWeight.Medium) }
                        }
                    },
                    trailingContent = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(Amounts.format(u.amountPaise), fontWeight = FontWeight.SemiBold)
                            OverflowMenu(listOf(
                                MenuAction("Skip this time", Icons.Default.EventBusy) { vm.skipOnce(u) },
                                MenuAction("Not a regular bill", Icons.Default.VisibilityOff) { vm.notABill(u) },
                            ))
                        }
                    },
                )
            }
        }
        item(key = "footer") {
            Text("From payments that repeat at a steady interval, and card statements. Dates are estimates.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = 16.dp))
            HiddenItemsRow("Hidden items", hidden, vm::showAgain)
        }
    }
}
