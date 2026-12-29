package com.shubhamy.paisalens.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import com.shubhamy.paisalens.app
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.shubhamy.paisalens.core.*
import com.shubhamy.paisalens.ingest.PaymentNotificationListener
import kotlinx.coroutines.withTimeoutOrNull
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale

enum class Tab(val label: String, val icon: ImageVector, val selected: ImageVector) {
    HOME("Home", Icons.Outlined.Home, Icons.Filled.Home),
    TXNS("Transactions", Icons.Outlined.ReceiptLong, Icons.Filled.ReceiptLong),
    INSIGHTS("Insights", Icons.Outlined.Insights, Icons.Filled.Insights),
    PRIVACY("Privacy", Icons.Outlined.Shield, Icons.Filled.Shield),
}

sealed interface Overlay {
    data class Txn(val id: Long) : Overlay
    data object Review : Overlay
    data object Unparsed : Overlay
    data object Budgets : Overlay
    data object Balances : Overlay
    data object Cards : Overlay
    data class Card(val last4: String) : Overlay
    data object Upcoming : Overlay
    /** The transactions behind a tapped number. */
    data class Drill(val drill: TxnFilter) : Overlay
    /** Debug demo only: a drill-down named by `-e PLOpen drill:<key>`, resolved once data loads. */
    data class DemoDrill(val key: String) : Overlay
    data object Accounts : Overlay
    /** [key] null = add a manual account. */
    data class AccountEdit(val key: String?) : Overlay
    /** Reconciliation report for an account and period (inclusive epoch days); [importId] = the statement it checks against. */
    data class Reconcile(val accountKey: String, val fromDay: Long, val toDay: Long, val importId: Long? = null) : Overlay
    /** Debug demo only: the report of the newest statement import for `-e PLOpen reconcile:<last4>`. */
    data class DemoReconcile(val last4: String) : Overlay
    /** Debug demo only: a transaction's "Why this?" or duplicate check for `-e PLOpen why:<which>` / `dup:<which>`. */
    data class DemoExplain(val key: String) : Overlay
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppScaffold(vm: AppViewModel, onRequestLock: (() -> Unit) -> Unit, onWiped: () -> Unit, initialOverlays: List<Overlay> = emptyList(), initialTab: Tab = Tab.HOME) {
    var tab by rememberSaveable { mutableStateOf(initialTab) }
    // Screens opened on top of the tabs; Back goes one step (card detail -> card list -> home).
    var stack by remember { mutableStateOf(initialOverlays) }
    val overlay = stack.lastOrNull()
    // Each tab and stack entry keeps its saved state (scroll, chosen view) while covered, so Back returns to where the user was.
    val saved = rememberSaveableStateHolder()
    val open: (Overlay) -> Unit = { stack = stack + it }
    val back: () -> Unit = { if (stack.isNotEmpty()) { saved.removeState("o${stack.lastIndex}"); stack = stack.dropLast(1) } }
    val money by vm.money.collectAsState()
    val demoViews by vm.views.collectAsState()
    (overlay as? Overlay.DemoDrill)?.let { d ->
        LaunchedEffect(d, demoViews, money) {
            if (demoViews.isEmpty()) return@LaunchedEffect
            val drill = demoDrill(d.key.removePrefix("drill:"), demoViews, money) ?: return@LaunchedEffect
            stack = stack.dropLast(1) + Overlay.Drill(drill)
        }
    }
    (overlay as? Overlay.DemoReconcile)?.let { d ->
        val imports by vm.statementImports.collectAsState()
        LaunchedEffect(d, imports) {
            val i = imports.firstOrNull { it.accountKey == "acct:${d.last4}" && it.fromDay != null && it.toDay != null } ?: return@LaunchedEffect
            stack = stack.dropLast(1) + Overlay.Reconcile(i.accountKey!!, i.fromDay!!, i.toDay!!, i.id)
        }
    }
    (overlay as? Overlay.DemoExplain)?.let { d ->
        val txns by vm.txns.collectAsState()
        LaunchedEffect(d, txns) {
            val id = vm.demoSubject(d.key.substringAfter(':')) ?: return@LaunchedEffect
            vm.setWhyExpanded(true)
            if (d.key.startsWith("dup:")) vm.demoCheckSheet.value = true
            stack = stack.dropLast(1) + Overlay.Txn(id)
        }
    }
    val snackbar = remember { SnackbarHostState() }
    val status by vm.status.collectAsState()
    LaunchedEffect(status) { status?.let { snackbar.showSnackbar(it, duration = SnackbarDuration.Long); vm.clearStatus() } }
    val importDone by vm.importDone.collectAsState()
    LaunchedEffect(importDone) {
        val d = importDone ?: return@LaunchedEffect
        val result = snackbar.showSnackbar(d.message, actionLabel = "Reconcile", withDismissAction = true, duration = SnackbarDuration.Long)
        vm.clearImportDone()
        if (result == SnackbarResult.ActionPerformed) open(d.reconcile)
    }
    val undo by vm.undo.collectAsState()
    LaunchedEffect(undo) {
        val u = undo ?: return@LaunchedEffect
        // Undo goes first: a status message already showing makes way for it.
        snackbar.currentSnackbarData?.dismiss()
        val result = withTimeoutOrNull(5_000) { snackbar.showSnackbar(u.message, actionLabel = "Undo", duration = SnackbarDuration.Indefinite) }
        if (result == SnackbarResult.ActionPerformed) vm.undoLast() else vm.clearUndo(u)
    }

    PdfPasswordDialog(vm)
    StatementAccountDialog(vm)
    ImportIssueDialog(vm, open)
    val book by vm.book.collectAsState()

    BackHandler(enabled = overlay != null || tab != Tab.HOME) { if (overlay != null) back() else tab = Tab.HOME }

    Scaffold(
        topBar = {
            Surface(color = MaterialTheme.colorScheme.background) {
                Row(Modifier.statusBarsPadding().fillMaxWidth().height(60.dp).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (overlay != null) IconButton(onClick = back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
                    else { LensMark(32.dp); Spacer(Modifier.width(10.dp)) }
                    Text(
                        when (overlay) {
                            is Overlay.Txn -> "Transaction"; Overlay.Review -> "Review"; Overlay.Unparsed -> "Skipped messages"; Overlay.Budgets -> "Budgets"
                            Overlay.Balances -> "Balances"; Overlay.Cards -> "Credit cards"; Overlay.Upcoming -> "Upcoming"
                            is Overlay.Card -> money.cards.firstOrNull { it.last4 == overlay.last4 }?.title ?: "Card"
                            is Overlay.Drill -> overlay.drill.title.ifBlank { "Transactions" }
                            is Overlay.DemoDrill -> "Transactions"
                            Overlay.Accounts -> "My accounts"
                            is Overlay.AccountEdit -> if (overlay.key == null) "Add account" else "Edit account"
                            is Overlay.Reconcile, is Overlay.DemoReconcile -> "Reconcile"
                            is Overlay.DemoExplain -> "Transaction"
                            null -> "Paisa Lens"
                        },
                        style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f),
                    )
                    if (overlay == null) PrivacyTag(onClick = { tab = Tab.PRIVACY }, compact = true)
                }
            }
        },
        bottomBar = {
            if (overlay == null) NavigationBar {
                Tab.entries.forEach { t ->
                    NavigationBarItem(selected = tab == t, onClick = { tab = t }, icon = { Icon(if (tab == t) t.selected else t.icon, null) }, label = { Text(t.label) })
                }
            }
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { pad ->
        val aiTxnIds by vm.aiTxnIds.collectAsState()
        Box(Modifier.padding(pad).fillMaxSize()) { CompositionLocalProvider(LocalAccountBook provides book, LocalAiTxnIds provides aiTxnIds) {
            saved.SaveableStateProvider(if (overlay != null) "o${stack.lastIndex}" else "tab:${tab.name}") {
                when (val o = overlay) {
                    is Overlay.Txn -> TxnDetailScreen(vm, o.id, open, back)
                    Overlay.Review -> ReviewScreen(vm)
                    Overlay.Unparsed -> UnparsedScreen(vm)
                    Overlay.Budgets -> BudgetsScreen(vm)
                    Overlay.Balances -> BalancesScreen(vm, open)
                    Overlay.Cards -> CardsScreen(vm, open)
                    is Overlay.Card -> CardDetailScreen(vm, o.last4, open, back)
                    Overlay.Upcoming -> UpcomingScreen(vm, open)
                    is Overlay.Drill -> DrillDownScreen(vm, o.drill, open)
                    is Overlay.DemoDrill -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                    Overlay.Accounts -> AccountsScreen(vm, open)
                    is Overlay.AccountEdit -> AccountEditScreen(vm, o.key, open, back)
                    is Overlay.Reconcile -> ReconcileScreen(vm, o, open)
                    is Overlay.DemoReconcile -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                    is Overlay.DemoExplain -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                    null -> when (tab) {
                        Tab.HOME -> HomeScreen(vm, open = open, goTo = { tab = it })
                        Tab.TXNS -> TransactionsScreen(vm, open = { open(Overlay.Txn(it)) })
                        Tab.INSIGHTS -> InsightsScreen(vm, open = open)
                        Tab.PRIVACY -> PrivacyScreen(vm, onRequestLock, onWiped, open = open)
                    }
                }
            }
        } }
    }
}

fun YearMonth.label(): String = month.getDisplayName(TextStyle.FULL, Locale.ENGLISH) + " " + year

@Composable
fun MonthSwitcher(vm: AppViewModel) {
    val month by vm.month.collectAsState()
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = { vm.month.value = month.minusMonths(1) }) { Icon(Icons.Default.ChevronLeft, "Previous month") }
        Text(month.label(), style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        IconButton(onClick = { vm.month.value = month.plusMonths(1) }, enabled = month < YearMonth.now()) { Icon(Icons.Default.ChevronRight, "Next month") }
    }
}

@Composable
fun HomeScreen(vm: AppViewModel, open: (Overlay) -> Unit, goTo: (Tab) -> Unit) {
    val ctx = LocalContext.current
    val views by vm.views.collectAsState()
    val month by vm.month.collectAsState()
    val reviews by vm.reviews.collectAsState()
    val budgets by vm.budgets.collectAsState()
    val insights = remember { Insights() }
    val summary = remember(views, month) { insights.summary(views, month) }
    val trend = remember(views, month) { insights.trend(views, month, 6) }
    val notes = remember(views, month) { insights.insights(views, month) }
    val smsOn = remember { ctx.hasSms() }
    val notifOn = remember { PaymentNotificationListener.isEnabled(ctx) }
    val money by vm.money.collectAsState()
    val noStoredAccounts by vm.noStoredAccounts.collectAsState()

    val scanResult by vm.scanResult.collectAsState()
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)) {
        item(key = "update") { UpdateCard() }
        if (smsOn) item(key = "smallsms") { SmallPaymentsCard { goTo(Tab.PRIVACY) } }
        item { MonthSwitcher(vm) }
        if (views.isEmpty()) {
            item {
                EmptyState("No transactions yet", "Turn on bank SMS or payment notifications, or import a statement. Everything is read on this phone.") {
                    Button(onClick = { goTo(Tab.PRIVACY) }) { Text("Choose sources") }
                }
            }
            // Card statements can arrive before any payment does.
            moneyPanels(money, open)
            return@LazyColumn
        }
        item {
            Surface(onClick = { open(Overlay.Drill(summary.spentDrill)) }, shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.primaryContainer, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(20.dp)) {
                    Text("Spent in ${month.month.getDisplayName(TextStyle.FULL, Locale.ENGLISH)}", style = MaterialTheme.typography.labelLarge)
                    Text(Amounts.format(summary.netSpentPaise), style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.Bold)
                    val overall = budgets.firstOrNull { it.key == "ALL" }
                    if (overall != null) {
                        val pct = (summary.netSpentPaise.toFloat() / overall.monthlyPaise).coerceIn(0f, 1f)
                        Spacer(Modifier.height(8.dp))
                        LinearProgressIndicator(progress = { pct }, modifier = Modifier.fillMaxWidth(), color = if (pct >= 1f) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary)
                        Text("${(pct * 100).toInt()}% of ${Amounts.format(overall.monthlyPaise)} budget", style = MaterialTheme.typography.labelSmall)
                    }
                    // Every counted transaction, in or out: its own drill-down so the count matches.
                    Text("${summary.txnCount} transactions ›", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.7f),
                        modifier = Modifier.padding(top = 4.dp).clickable(onClickLabel = "Show all transactions this month") { open(Overlay.Drill(summary.countDrill)) }.padding(vertical = 4.dp))
                }
            }
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                StatTile("Income", Amounts.format(summary.incomePaise), Modifier.weight(1f), accent = MaterialTheme.colorScheme.secondary) { open(Overlay.Drill(summary.incomeDrill)) }
                StatTile("Refunds", Amounts.format(summary.refundsPaise), Modifier.weight(1f)) { open(Overlay.Drill(summary.refundsDrill)) }
            }
        }
        noStoredAccounts?.let { none -> item(key = "accounts") { MyAccountsCard(none) { open(Overlay.Accounts) } } }
        item(key = "duplicates") { DuplicatesCard(reviews.size, scanResult, onReview = { open(Overlay.Review) }, onCheck = { vm.checkForDuplicates() }) }
        moneyPanels(money, open)
        if (!smsOn || !notifOn) item {
            Card(onClick = { goTo(Tab.PRIVACY) }, modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Sensors, null)
                    Spacer(Modifier.width(12.dp))
                    Text(when { !smsOn && !notifOn -> "Bank SMS and payment notifications are off"; !smsOn -> "Bank SMS reading is off"; else -> "Payment notifications are off" } + ": some payments may be missing.",
                        Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        if (notes.isNotEmpty()) {
            item { SectionTitle("What stands out") }
            items(notes) { n ->
                ListItem(modifier = Modifier.clickable { open(Overlay.Drill(n.drill)) }, leadingContent = { Text(n.emoji, style = MaterialTheme.typography.titleLarge) },
                    headlineContent = { Text(n.title, fontWeight = FontWeight.Medium) }, supportingContent = { Text(n.detail) })
            }
        }
        item {
            SectionTitle("Last 6 months")
            ColumnChart(trend.map { (m, v) -> m.month.getDisplayName(TextStyle.SHORT, Locale.ENGLISH) to v }) { i -> open(Overlay.Drill(TxnFilter.spent(trend[i].first))) }
        }
        if (summary.byCategory.isNotEmpty()) {
            item { SectionTitle("Where it went") }
            val max = summary.byCategory.first().second
            items(summary.byCategory) { (c, v) ->
                BarRow(c.label, v, max, categoryColor(c), leading = c.emoji, sub = "${v * 100 / summary.spentPaise.coerceAtLeast(1)}%") { open(Overlay.Drill(summary.categoryDrill(c))) }
            }
        }
        if (summary.topMerchants.isNotEmpty()) {
            item { SectionTitle("Top merchants") }
            val max = summary.topMerchants.first().second
            items(summary.topMerchants.take(6)) { (m, v) -> BarRow(m, v, max, MaterialTheme.colorScheme.secondary) { open(Overlay.Drill(summary.merchantDrill(m))) } }
        }
        // By account (linked cards under their account, nicknames shown); by channel when no alert named an account.
        val byAccount = summary.byAccount
        if (byAccount.any { it.first != null } && byAccount.size > 1) {
            item {
                SectionTitle("How you paid")
                val max = byAccount.first().second
                byAccount.forEach { (a, v) -> BarRow(summary.accountLabel(a), v, max, Brand.Series[4]) { open(Overlay.Drill(summary.accountDrill(a))) } }
            }
        } else if (summary.byChannel.size > 1) {
            item {
                SectionTitle("How you paid")
                val max = summary.byChannel.first().second
                summary.byChannel.forEach { (ch, v) -> BarRow(Insights.channelLabel(ch), v, max, Brand.Series[4]) { open(Overlay.Drill(summary.channelDrill(ch))) } }
            }
        }
        item { Spacer(Modifier.height(24.dp)) }
    }
}

/** The way into "My accounts" from Home, between the month's tiles and the money panels (as on iOS). */
@Composable
private fun MyAccountsCard(noneStored: Boolean, onClick: () -> Unit) {
    Card(onClick = onClick, modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.08f))) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.ManageAccounts, null, tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text("My accounts", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text(if (noneStored) "Tell the app which accounts are yours, so transfers and card bills aren't counted as spending"
                     else "Nicknames, types, linked cards, not mine, reconcile",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.width(8.dp))
            Icon(Icons.Default.ChevronRight, null)
        }
    }
}

val DAY_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE, d MMM", Locale.ENGLISH)
val TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("h:mm a", Locale.ENGLISH)

/** Open "possible duplicate" questions, and the manual check, always within reach. Same card as iOS. */
@Composable
private fun DuplicatesCard(open: Int, lastResult: String?, onReview: () -> Unit, onCheck: () -> Unit) {
    val tint = if (open > 0) MaterialTheme.colorScheme.tertiary.copy(alpha = 0.14f) else MaterialTheme.colorScheme.primary.copy(alpha = 0.08f)
    Card(Modifier.fillMaxWidth().padding(top = 12.dp), colors = CardDefaults.cardColors(containerColor = tint)) {
        Row(Modifier.padding(start = 16.dp, end = 12.dp, top = 12.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.ContentCopy, null, tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text("Duplicates", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text(if (open > 0) "$open possible duplicate${if (open > 1) "s" else ""} to check" else lastResult ?: "Look for payments counted twice",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.width(8.dp))
            val padding = PaddingValues(horizontal = 12.dp)
            if (open > 0) {
                Button(onClick = onReview, contentPadding = padding) { Text("Review") }
                Spacer(Modifier.width(6.dp))
            }
            OutlinedButton(onClick = onCheck, contentPadding = padding) { Text("Check now") }
        }
    }
}

/**
 * From 1 January 2027 RBI lets banks stop texting payments of ₹500 or less (they must still email, when
 * they have an address), so an SMS-only setup can quietly miss them. Shown until put away.
 */
@Composable
private fun SmallPaymentsCard(sources: () -> Unit) {
    val prefs = LocalContext.current.app.prefs
    var seen by remember { mutableStateOf(prefs.smallSmsNoticeSeen) }
    if (seen) return
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer), modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
        Column(Modifier.padding(16.dp)) {
            Text("Small payments may stop showing up", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Text("From 1 January 2027, banks can choose not to send SMS for payments of ₹500 or less. To keep counting them, turn on " +
                "notification access here, and make sure your bank has your email address. Importing a statement fills any gaps.", style = MaterialTheme.typography.bodySmall)
            Row(Modifier.padding(top = 8.dp)) {
                Button(onClick = sources) { Text("Check sources") }
                Spacer(Modifier.width(8.dp))
                TextButton(onClick = { prefs.smallSmsNoticeSeen = true; seen = true }) { Text("Got it") }
            }
        }
    }
}
