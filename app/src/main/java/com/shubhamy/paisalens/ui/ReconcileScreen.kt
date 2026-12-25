package com.shubhamy.paisalens.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.shubhamy.paisalens.core.*
import com.shubhamy.paisalens.data.ReconciliationEntity
import com.shubhamy.paisalens.data.StatementImportEntity
import com.shubhamy.paisalens.data.TxnEntity
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val SHORT_DAY = DateTimeFormatter.ofPattern("d MMM", Locale.ENGLISH)
private val LONG_DAY = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH)
fun dayLabel(epochDay: Long, long: Boolean = false): String = LocalDate.ofEpochDay(epochDay).format(if (long) LONG_DAY else SHORT_DAY)
private fun tsDay(ts: Long) = Instant.ofEpochMilli(ts).atZone(ZoneId.systemDefault()).toLocalDate().toEpochDay()
private fun periodLabel(p: Reconcile.Period) = "${dayLabel(p.fromDay)} – ${dayLabel(p.toDay, long = true)}"

/** "✓ reconciled to 30 Nov" for an account's newest mark, or the note that a change cleared it. */
fun reconciledLine(key: String, marks: List<ReconciliationEntity>, cleared: Set<String>): String? {
    marks.filter { it.accountKey == key }.maxByOrNull { it.throughDay }?.let { return "✓ reconciled to ${dayLabel(it.throughDay)}" }
    val c = cleared.filter { it.startsWith("$key|") }.mapNotNull { it.substringAfter('|').toLongOrNull() }.maxOrNull() ?: return null
    return "Reconciliation to ${dayLabel(c)} cleared by a later change"
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ReconcileScreen(vm: AppViewModel, o: Overlay.Reconcile, open: (Overlay) -> Unit) {
    val report by remember(o) { vm.reconcileReport(o) }.collectAsState(initial = null)
    val txns by vm.txns.collectAsState()
    val marks by vm.reconciliations.collectAsState()
    val accounts by vm.accounts.collectAsState()
    val reviews by vm.reviews.collectAsState()
    val hints by vm.reviewHints.collectAsState()
    val scanResult by vm.scanResult.collectAsState()
    val byId = remember(txns) { txns.associateBy { it.id } }
    LaunchedEffect(Unit) { vm.judgePairs() }
    var addRow by remember { mutableStateOf<Reconcile.SkippedRow?>(null) }
    var moving by remember { mutableStateOf<TxnEntity?>(null) }
    var deleting by remember { mutableStateOf<Long?>(null) }
    var showAllNew by remember { mutableStateOf(false) }
    val r = report ?: run { Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }; return }
    val marked = marks.any { it.accountKey == r.scope.key && it.throughDay >= r.throughDay }
    val dupIds = r.duplicates.mapTo(HashSet()) { it.id }
    val dups = AiPairHint.order(reviews.filter { it.id in dupIds }) { hints[it.id] }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)) {
        item(key = "head") {
            Text(r.scope.name, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Text(periodLabel(r.period) + (r.statement?.let { " · ${it.fileName}" } ?: " · from your balance messages"),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text("Checks that what Paisa Lens has for this account matches the bank, on this phone.", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
        }

        // 1. Balance check
        val b = r.balance
        if (b != null) item(key = "balance") { BalanceCard(r, b, byId, open, onAccept = { vm.acceptDifference(r) }, onAddRow = { addRow = it }) }
        else r.balanceNote?.let { n -> item(key = "nobalance") { Text(n, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 12.dp)) } }

        // 2. New from the statement
        if (r.newFromStatement.isNotEmpty()) {
            item(key = "new") {
                SectionTitle("On the statement, not in the app before (${r.newFromStatement.size})")
                Text("Added by this import: no SMS or notification had told the app about them.", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            val list = r.newFromStatement.mapNotNull { byId[it] }
            items(if (showAllNew) list else list.take(4), key = { "n${it.id}" }) { t -> TxnRow(t) { open(Overlay.Txn(t.id)) } }
            if (list.size > 4 && !showAllNew) item(key = "newmore") { TextButton(onClick = { showAllNew = true }) { Text("Show all ${list.size}") } }
        }

        // 3. In the app, not on the statement
        if (r.notOnStatement.isNotEmpty() || r.keptNotOnStatement.isNotEmpty()) {
            item(key = "noton") {
                SectionTitle("In the app, not on the statement (${r.notOnStatement.size})")
                Text("Usually a duplicate, the wrong account, a failed or reversed payment, or one still pending.", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            items(r.notOnStatement.mapNotNull { byId[it] }, key = { "x${it.id}" }) { t ->
                OutlinedCard(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                    TxnRow(t) { open(Overlay.Txn(t.id)) }
                    FlowRow(Modifier.padding(start = 8.dp, end = 8.dp, bottom = 4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(onClick = { deleting = t.id }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
                        TextButton(onClick = { moving = t }) { Text("Move…") }
                        TextButton(onClick = { vm.markFailed(t.id) }) { Text("Failed / reversed") }
                        TextButton(onClick = { vm.keep(t.id) }) { Text("Keep") }
                    }
                }
            }
            if (r.keptNotOnStatement.isNotEmpty()) item(key = "kept") {
                Text("Kept as they are: ${r.keptNotOnStatement.size}", style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(top = 8.dp))
                r.keptNotOnStatement.mapNotNull { byId[it] }.forEach { t ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("${Categorizer.displayName(t.counterparty)} · ${Amounts.format(t.amountPaise)}", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                        TextButton(onClick = { vm.unkeep(t.id) }) { Text("Undo") }
                    }
                }
            }
        }

        // 4. Mismatches
        if (r.mismatches.isNotEmpty()) {
            item(key = "mm") {
                SectionTitle("Amount or date mismatches (${r.mismatches.size})")
                Text("A statement row was combined with an alert that says something else.", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            items(r.mismatches, key = { "m${it.txnId}" }) { m ->
                val t = byId[m.txnId] ?: return@items
                OutlinedCard(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                    TxnRow(t) { open(Overlay.Txn(t.id)) }
                    Row(Modifier.padding(start = 16.dp, end = 8.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(when (m.kind) {
                            Reconcile.MismatchKind.AMOUNT -> "Statement ${Amounts.format(m.statementPaise)}, alert ${Amounts.format(m.otherPaise)}"
                            Reconcile.MismatchKind.DATE -> "Statement and alert are ${m.dayDiff} days apart"
                        }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary, modifier = Modifier.weight(1f))
                        TextButton(onClick = { open(Overlay.Txn(t.id)) }) { Text("Open") }
                        TextButton(onClick = { vm.keep(t.id) }) { Text("Keep") }
                    }
                }
            }
        }

        // 5. Possible duplicates
        item(key = "dups") {
            SectionTitle(if (r.duplicates.isEmpty()) "Possible duplicates" else "Possible duplicates (${r.duplicates.size})")
        }
        items(dups, key = { "d${it.id}" }) { rv ->
            val a = byId[rv.otherTxnId] ?: return@items
            val b = byId[rv.txnId] ?: return@items
            ReviewCard(rv, a, b, hints[rv.id]?.text) { vm.resolve(rv, it) }
        }
        item(key = "dupcheck") {
            TextButton(onClick = { vm.checkForDuplicates() }, contentPadding = PaddingValues(horizontal = 0.dp)) {
                Icon(Icons.Default.ContentCopy, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("Check for duplicates")
            }
            scanResult?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }

        // 6. Result
        item(key = "result") { ResultCard(r, marked, onMark = { vm.markReconciled(r) }) }
        item { Spacer(Modifier.height(32.dp)) }
    }

    addRow?.let { row -> AddRowDialog(row, r, onDismiss = { addRow = null }) { day, amount, dir -> vm.addStatementRow(r, row.text, day, amount, dir); addRow = null } }
    moving?.let { t ->
        MoveDialog(t, accounts.filter { !Matcher.sameAccount(it.last4, t.accountLast4 ?: "") }, onDismiss = { moving = null }) { vm.moveToAccount(t.id, it); moving = null }
    }
    deleting?.let { id -> DeleteTxnDialog(1, onConfirm = { vm.deleteTxns(listOf(id)); deleting = null }) { deleting = null } }
}

@Composable
private fun BalanceCard(r: Reconcile.Report, b: Reconcile.BalanceCheck, byId: Map<Long, TxnEntity>, open: (Overlay) -> Unit,
                        onAccept: () -> Unit, onAddRow: (Reconcile.SkippedRow) -> Unit) {
    SectionTitle("Balance check")
    val ok = b.differencePaise == 0L
    Card(colors = CardDefaults.cardColors(containerColor = if (ok) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.errorContainer),
        modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            @Composable fun line(label: String, v: String, bold: Boolean = false) = Row(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, fontWeight = if (bold) FontWeight.SemiBold else null)
                Text(v, style = MaterialTheme.typography.bodyMedium, fontWeight = if (bold) FontWeight.SemiBold else FontWeight.Medium)
            }
            when (b) {
                is Reconcile.BalanceCheck.FromStatement -> {
                    line("Opening balance", Amounts.format(b.openingPaise))
                    line("+ Money in", Amounts.format(b.creditsPaise))
                    line("− Money out", Amounts.format(b.debitsPaise))
                    line("= Expected closing", Amounts.format(b.expectedPaise), bold = true)
                    line("Closing on the statement", Amounts.format(b.closingPaise), bold = true)
                }
                is Reconcile.BalanceCheck.FromApp -> {
                    line("Balance on ${dayLabel(tsDay(b.firstAt))}", Amounts.format(b.firstPaise))
                    line("+ Money in", Amounts.format(b.creditsPaise))
                    line("− Money out", Amounts.format(b.debitsPaise))
                    line("Balance on ${dayLabel(tsDay(b.lastAt))}", Amounts.format(b.lastPaise), bold = true)
                }
            }
            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(if (ok) Icons.Default.CheckCircle else Icons.Default.Error, null,
                    tint = if (ok) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.error)
                Spacer(Modifier.width(8.dp))
                Text(
                    when {
                        ok -> "It adds up"
                        b is Reconcile.BalanceCheck.FromApp && b.gap != null ->
                            "${Amounts.format(kotlin.math.abs(b.gap.differencePaise))} unaccounted between ${dayLabel(tsDay(b.gap.fromAt))} and ${dayLabel(tsDay(b.gap.toAt))}"
                        else -> "Off by ${Amounts.format(kotlin.math.abs(b.differencePaise))}" + if (b is Reconcile.BalanceCheck.FromStatement) ": rows were skipped or misread" else ""
                    },
                    style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold,
                )
            }
            if (!ok) TextButton(onClick = onAccept) { Text("Accept difference") }
        }
    }
    if (b is Reconcile.BalanceCheck.FromApp && b.gap != null) {
        Text("Two balance messages in a row don't add up. The transactions around the gap:", style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
        b.gap.txnIds.mapNotNull { byId[it] }.forEach { t -> TxnRow(t) { open(Overlay.Txn(t.id)) } }
    }
    if (b is Reconcile.BalanceCheck.FromStatement && b.skipped.isNotEmpty()) {
        Text("Rows the app couldn't read (${b.skipped.size})", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 12.dp))
        b.skipped.forEach { s ->
            OutlinedCard(Modifier.fillMaxWidth().padding(top = 6.dp)) {
                Row(Modifier.padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(s.text, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f), maxLines = 3, overflow = TextOverflow.Ellipsis)
                    if (s.handled) Text("Added ✓", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.secondary, modifier = Modifier.padding(8.dp))
                    else TextButton(onClick = { onAddRow(s) }) { Text("Add manually") }
                }
            }
        }
    }
}

@Composable
private fun ResultCard(r: Reconcile.Report, marked: Boolean, onMark: () -> Unit) {
    SectionTitle("Result")
    val open = (if ((r.balance?.differencePaise ?: 0L) != 0L) 1 else 0) + r.notOnStatement.size + r.mismatches.size + r.duplicates.size
    Card(colors = CardDefaults.cardColors(containerColor = if (r.clean) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant),
        modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            if (r.clean) {
                Text("Reconciled ✓ through ${dayLabel(r.throughDay, long = true)}", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Text(if (r.balance == null) "Nothing left to check. There were no balances to compare, so only the transactions were checked."
                    else "Everything above matches the bank.", style = MaterialTheme.typography.bodySmall)
                if (marked) Text("Marked. A later change to a transaction on or before this date clears the mark.", style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(top = 8.dp), color = MaterialTheme.colorScheme.onPrimaryContainer)
                else Button(onClick = onMark, modifier = Modifier.padding(top = 12.dp)) { Text("Mark reconciled through ${dayLabel(r.throughDay)}") }
            } else {
                Text("$open item${if (open == 1) "" else "s"} to check", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Text("Fix or keep each one above. When everything matches you can mark this account reconciled through ${dayLabel(r.throughDay)}.",
                    style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun AddRowDialog(row: Reconcile.SkippedRow, r: Reconcile.Report, onDismiss: () -> Unit, onAdd: (Long, Long, Direction) -> Unit) {
    var amount by remember(row) { mutableStateOf(row.amountGuess?.let { "${it / 100}.${"%02d".format(Locale.ROOT, it % 100)}" } ?: "") }
    val lower = row.text.lowercase()
    var credit by remember(row) { mutableStateOf(Regex("""\b(cr|credit|deposit|neft cr|imps cr|refund|salary)\b""").containsMatchIn(lower)) }
    val fmt = DateTimeFormatter.ofPattern("dd/MM/yyyy", Locale.ENGLISH)
    var date by remember(row) { mutableStateOf(LocalDate.ofEpochDay(row.dayGuess ?: r.throughDay).format(fmt)) }
    val paise = Amounts.toPaise(amount)
    val day = StatementImporter.parseDate(date)?.toLocalDate()?.toEpochDay()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add this row") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(row.text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedTextField(amount, { amount = it.filter { c -> c.isDigit() || c == '.' } }, label = { Text("Amount (₹)") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.padding(top = 8.dp))
                OutlinedTextField(date, { date = it.take(10) }, label = { Text("Date (dd/mm/yyyy)") }, singleLine = true, isError = day == null)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    listOf(false to "Money out", true to "Money in").forEach { (v, label) ->
                        Row(Modifier.selectable(selected = credit == v, role = Role.RadioButton, onClick = { credit = v }).padding(end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = credit == v, onClick = null); Spacer(Modifier.width(4.dp)); Text(label)
                        }
                    }
                }
                Text("Added as a row of ${r.statement?.fileName ?: "the statement"} on ${r.scope.name}.", style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { TextButton(enabled = paise != null && paise > 0 && day != null, onClick = { onAdd(day!!, paise!!, if (credit) Direction.CREDIT else Direction.DEBIT) }) { Text("Add") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun MoveDialog(t: TxnEntity, choices: List<Account>, onDismiss: () -> Unit, onPick: (String) -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Move to which account?") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("${Categorizer.displayName(t.counterparty)} · ${Amounts.format(t.amountPaise)}", style = MaterialTheme.typography.bodySmall)
                if (choices.isEmpty()) Text("No other accounts yet. Add one in My accounts.", style = MaterialTheme.typography.bodySmall)
                choices.forEach { a ->
                    ListItem(headlineContent = { Text(a.fullName) }, supportingContent = { Text(a.type.label) }, modifier = Modifier.clickable { onPick(a.last4) })
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** "Reconcile…": pick a period (default last full month) or one of the account's imported statements. */
@Composable
fun ReconcilePickDialog(accountKey: String, imports: List<StatementImportEntity>, onDismiss: () -> Unit, onPick: (Overlay.Reconcile) -> Unit) {
    val today = LocalDate.now()
    val months = (1..3).map { YearMonth.from(today).minusMonths(it.toLong()) }
    val mine = imports.filter { it.accountKey == accountKey && it.fromDay != null && it.toDay != null }.take(5)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Reconcile which period?") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                @Composable fun option(label: String, sub: String?, o: Overlay.Reconcile) =
                    ListItem(headlineContent = { Text(label) }, supportingContent = sub?.let { { Text(it) } }, modifier = Modifier.clickable { onPick(o) },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent))
                if (mine.isNotEmpty()) Text("Against a statement", style = MaterialTheme.typography.labelLarge)
                mine.forEach { i -> option("${dayLabel(i.fromDay!!)} – ${dayLabel(i.toDay!!, long = true)}", i.fileName, Overlay.Reconcile(accountKey, i.fromDay, i.toDay, i.id)) }
                Text("Against your balance messages", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = if (mine.isEmpty()) 0.dp else 8.dp))
                months.forEachIndexed { n, m ->
                    option(m.label(), if (n == 0) "Last full month" else null, Overlay.Reconcile(accountKey, m.atDay(1).toEpochDay(), m.atEndOfMonth().toEpochDay()))
                }
                option("This month so far", null, Overlay.Reconcile(accountKey, today.withDayOfMonth(1).toEpochDay(), today.toEpochDay()))
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
