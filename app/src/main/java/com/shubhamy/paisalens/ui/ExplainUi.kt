package com.shubhamy.paisalens.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.HelpOutline
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.shubhamy.paisalens.core.*
import com.shubhamy.paisalens.data.RecordEntity
import com.shubhamy.paisalens.data.ReviewEntity
import com.shubhamy.paisalens.data.TxnEntity
import kotlinx.coroutines.launch
import java.time.ZoneId

// "Why this?" on a transaction's detail and its "Check for duplicates" sheet
// (docs/specs/explain-transaction.md). The words come from `Explain`; this only shows them.
// Mirrors ios/PaisaLens/UI/ExplainViews.swift.

private val ExplainLine.Icon.vector: ImageVector
    get() = when (this) {
        ExplainLine.Icon.SMS -> Icons.Default.Sms
        ExplainLine.Icon.NOTIFICATION -> Icons.Default.Notifications
        ExplainLine.Icon.EMAIL -> Icons.Default.Email
        ExplainLine.Icon.STATEMENT -> Icons.Default.Description
        ExplainLine.Icon.ORDER -> Icons.Default.ShoppingBag
        ExplainLine.Icon.MANUAL -> Icons.Default.Edit
        ExplainLine.Icon.AI -> Icons.Default.AutoAwesome
        ExplainLine.Icon.MERGE -> Icons.Default.Link
        ExplainLine.Icon.COUNTED -> Icons.Default.CheckCircle
        ExplainLine.Icon.NOT_COUNTED -> Icons.Default.RemoveCircle
        ExplainLine.Icon.CATEGORY -> Icons.Default.Sell
        ExplainLine.Icon.ACCOUNT -> Icons.Default.AccountBalance
        ExplainLine.Icon.CARD -> Icons.Default.CreditCard
        ExplainLine.Icon.WALLET -> Icons.Default.AccountBalanceWallet
        ExplainLine.Icon.LINK -> Icons.Default.SwapHoriz
        ExplainLine.Icon.RECURRING -> Icons.Default.Repeat
        ExplainLine.Icon.RECONCILED -> Icons.Default.Verified
        ExplainLine.Icon.QUESTION -> Icons.AutoMirrored.Filled.HelpOutline
    }

/** The collapsed-by-default section. Lines are worked out only while it is open. */
@Composable
fun WhyThisSection(vm: AppViewModel, txn: TxnEntity, records: List<RecordEntity>, open: (Overlay) -> Unit, changeCategory: () -> Unit) {
    val expanded by vm.whyExpanded.collectAsState()
    var checking by remember(txn.id) { mutableStateOf(false) }
    val demoCheck by vm.demoCheckSheet.collectAsState()
    LaunchedEffect(demoCheck) { if (demoCheck) { checking = true; vm.demoCheckSheet.value = false } }
    OutlinedCard(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().clickable(onClickLabel = if (expanded) "Collapse" else "Expand") { vm.setWhyExpanded(!expanded) }
                .semantics { stateDescription = if (expanded) "Expanded" else "Collapsed" }.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.AutoMirrored.Filled.HelpOutline, null, tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(8.dp))
            Text("Why this?", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            Icon(if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore, null)
        }
        if (expanded) WhyLines(vm, txn, records, open, changeCategory) { checking = true }
    }
    if (checking) DuplicateCheckSheet(vm, txn.id) { checking = false }
}

@Composable
private fun WhyLines(vm: AppViewModel, txn: TxnEntity, records: List<RecordEntity>, open: (Overlay) -> Unit, changeCategory: () -> Unit, check: () -> Unit) {
    val lines by remember(txn.id) { vm.explain(txn.id) }.collectAsState(initial = emptyList())
    val status by vm.aiStatus.collectAsState()
    val enabled by vm.aiEnabled.collectAsState()
    val reviews by vm.reviews.collectAsState()
    var shown by remember(txn.id) { mutableStateOf<Long?>(null) }
    LaunchedEffect(Unit) { vm.refreshAiStatus() }
    Column(Modifier.padding(start = 12.dp, end = 12.dp, bottom = 8.dp)) {
        if (AiUi.showActions(status, enabled) && lines.isNotEmpty()) SummaryRow(vm, txn.id, lines)
        lines.forEach { line ->
            when (val action = line.action) {
                is ExplainLine.Action.Raw -> LineRow(line, "Show text") { shown = action.recordId }
                ExplainLine.Action.ChangeCategory -> LineRow(line, "Change category", changeCategory)
                is ExplainLine.Action.OpenAccount -> LineRow(line, "Open account") { open(Overlay.AccountEdit(action.key)) }
                is ExplainLine.Action.OpenTxn -> LineRow(line, "Open transaction") { open(Overlay.Txn(action.id)) }
                is ExplainLine.Action.Drill -> LineRow(line, "See payments") { open(Overlay.Drill(action.filter)) }
                is ExplainLine.Action.Review -> {
                    LineRow(line, null, null)
                    reviews.firstOrNull { it.id == action.id }?.let { ReviewActions(vm, txn.id, it) }
                }
                null -> LineRow(line, null, null)
            }
        }
        OutlinedButton(onClick = check, modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
            Icon(Icons.Default.ContentCopy, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("Check for duplicates")
        }
    }
    records.firstOrNull { it.id == shown }?.let { RecordDialog(it) { shown = null } }
}

@Composable
private fun LineRow(line: ExplainLine, hint: String?, onClick: (() -> Unit)?) {
    Row(
        Modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable(onClickLabel = hint, onClick = onClick) else Modifier).padding(vertical = 6.dp),
    ) {
        Icon(line.icon.vector, null, Modifier.padding(top = 2.dp).size(18.dp), tint = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(line.text, style = MaterialTheme.typography.bodyMedium)
            if (hint != null) Text(hint, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
        }
    }
}

/** Never stored: gone with the screen, and dropped when the lines it was made from change. */
@Composable
private fun SummaryRow(vm: AppViewModel, txnId: Long, lines: List<ExplainLine>) {
    var summary by remember(txnId) { mutableStateOf<Pair<List<String>, String>?>(null) }
    var busy by remember(txnId) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val texts = lines.map { it.text }
    val s = summary
    if (s != null && s.first == texts) {
        Surface(color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f), shape = MaterialTheme.shapes.medium,
            modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp)) {
            Column(Modifier.padding(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.AutoAwesome, null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(6.dp))
                    Text("On-device AI", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary)
                }
                Text(s.second, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onPrimaryContainer)
            }
        }
    } else {
        TextButton(enabled = !busy, onClick = {
            busy = true
            scope.launch {
                // Failed or not trustworthy: nothing is shown.
                val text = vm.summarise(lines)
                if (text != null) summary = texts to text
                busy = false
            }
        }, contentPadding = PaddingValues(horizontal = 0.dp)) {
            Icon(Icons.Default.AutoAwesome, null, Modifier.size(18.dp)); Spacer(Modifier.width(10.dp)); Text("Summarise")
            if (busy) { Spacer(Modifier.width(8.dp)); CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp) }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ReviewActions(vm: AppViewModel, txnId: Long, review: ReviewEntity) {
    val other = if (review.txnId == txnId) review.otherTxnId else review.txnId
    FlowRow(Modifier.padding(start = 28.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (review.asTransfer) {
            Button(onClick = { vm.resolve(review, true) }) { Text("Yes, a transfer") }
            OutlinedButton(onClick = { vm.resolve(review, false) }) { Text("No, keep both") }
        } else {
            // Keeps the transaction on screen, whichever side of the question it was.
            Button(onClick = { vm.combinePayments(txnId, other) }) { Text("Same payment") }
            OutlinedButton(onClick = { vm.keepSeparate(txnId, other) }) { Text("Different") }
        }
    }
}

/** The raw text of one record, from a "where it came from" line. */
@Composable
private fun RecordDialog(r: RecordEntity, dismiss: () -> Unit) {
    val words = ExplainWords(ZoneId.systemDefault(), System.currentTimeMillis())
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("Original text") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                SelectionContainer { Text(r.raw, style = MaterialTheme.typography.bodyMedium) }
                Spacer(Modifier.height(8.dp))
                Text(words.dateTime(r.timestamp, r.toParsed().timeKnown) + if (r.sender.isEmpty()) "" else " · ${r.sender}",
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = { TextButton(onClick = dismiss) { Text("Done") } },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DuplicateCheckSheet(vm: AppViewModel, txnId: Long, dismiss: () -> Unit) {
    val check by remember(txnId) { vm.duplicateCheck(txnId) }.collectAsState(initial = null)
    val txns by vm.txns.collectAsState()
    val enabled by vm.aiEnabled.collectAsState()
    val status by vm.aiStatus.collectAsState()
    val ai = AiUi.showActions(status, enabled)
    val others = check?.suspects?.map { it.otherId }.orEmpty()
    val hints by remember(txnId, others) { vm.pairHints(txnId, others) }.collectAsState(initial = emptyMap())
    // A second opinion on the undecided ones: a hint only.
    val undecided = check?.suspects?.filter { !it.proven }?.map { it.otherId }.orEmpty()
    LaunchedEffect(ai, undecided) { if (ai) vm.askPairs(txnId, undecided) }
    ModalBottomSheet(onDismissRequest = dismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.padding(horizontal = 20.dp).verticalScroll(rememberScrollState()).padding(bottom = 32.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Check for duplicates", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                TextButton(onClick = dismiss) { Text("Done") }
            }
            val c = check ?: return@Column
            if (c.suspects.isEmpty()) {
                Row(Modifier.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.CheckCircle, null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(8.dp))
                    Text(DuplicateCheck.NONE, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                }
                if (c.ruledOut.isEmpty()) Text(DuplicateCheck.NO_CANDIDATES, style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            c.suspects.forEach { s ->
                val other = txns.firstOrNull { it.id == s.otherId } ?: return@forEach
                SectionTitle("Possible duplicate")
                OutlinedCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(bottom = 12.dp)) {
                        if (s.proven) Row(Modifier.padding(start = 16.dp, top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.Verified, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
                            Spacer(Modifier.width(6.dp))
                            Text("Proven by balance", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                        }
                        TxnRow(other, transparent = true) {}
                        Column(Modifier.padding(horizontal = 16.dp)) {
                            val words = ExplainWords(ZoneId.systemDefault(), System.currentTimeMillis())
                            Text(words.dateTime(other.timestamp, other.timeKnown), style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Evidence("For one payment", s.evidenceFor, Icons.Default.AddCircleOutline)
                            if (s.evidenceAgainst.isNotEmpty()) Evidence("Against", s.evidenceAgainst, Icons.Default.RemoveCircleOutline)
                            val hint = hints[s.otherId]?.text
                            if (!s.proven && ai && hint != null) Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.AutoAwesome, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
                                Spacer(Modifier.width(6.dp))
                                Text(hint, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium, color = MaterialTheme.colorScheme.primary)
                            }
                            // The snackbar with Undo sits under the sheet, so the sheet closes.
                            Button(onClick = { vm.combinePayments(txnId, s.otherId); dismiss() }, modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) {
                                Text("Same payment — combine")
                            }
                            OutlinedButton(onClick = { vm.keepSeparate(txnId, s.otherId) }, modifier = Modifier.fillMaxWidth()) { Text("Different payments") }
                        }
                    }
                }
            }
            if (c.ruledOut.isNotEmpty()) {
                SectionTitle(if (c.suspects.isEmpty()) "Closest payments, and why not" else "Also checked")
                c.ruledOut.take(3).forEach { Text(it.text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(vertical = 4.dp)) }
            }
        }
    }
}

@Composable
private fun Evidence(title: String, lines: List<String>, icon: ImageVector) {
    Text(title, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
    lines.forEach {
        Row(Modifier.padding(top = 4.dp)) {
            Icon(icon, null, Modifier.padding(top = 2.dp).size(14.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(6.dp))
            Text(it, style = MaterialTheme.typography.bodySmall)
        }
    }
}
