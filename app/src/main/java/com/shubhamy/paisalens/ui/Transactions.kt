package com.shubhamy.paisalens.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.shubhamy.paisalens.core.*
import com.shubhamy.paisalens.data.ReviewEntity
import com.shubhamy.paisalens.data.TxnEntity
import com.shubhamy.paisalens.data.UnparsedEntity
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

private fun TxnEntity.date(): LocalDate = Instant.ofEpochMilli(timestamp).atZone(ZoneId.systemDefault()).toLocalDate()

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun TransactionsScreen(vm: AppViewModel, open: (Long) -> Unit) {
    val all by vm.txns.collectAsState()
    var query by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf<Category?>(null) }
    var showImport by remember { mutableStateOf(false) }
    var showAdd by remember { mutableStateOf(false) }
    val list = remember(all, query, filter) {
        all.filter { t ->
            (filter == null || t.category == filter) &&
                (query.isBlank() || Categorizer.displayName(t.counterparty).contains(query, true) || t.counterparty?.contains(query, true) == true ||
                    Amounts.format(t.amountPaise).contains(query) || t.note?.contains(query, true) == true)
        }
    }
    val grouped = remember(list) { list.groupBy { it.date() } }
    val usedCats = remember(all) { all.map { it.category }.distinct().sortedBy { it.ordinal } }
    // Long-press a row to start selecting; taps then add or remove rows.
    var selected by rememberSaveable { mutableStateOf(setOf<Long>()) }
    val visibleSelected = remember(selected, list) { list.map { it.id }.filter { it in selected } }
    val selecting = selected.isNotEmpty()
    var confirmDelete by remember { mutableStateOf(false) }
    androidx.activity.compose.BackHandler(enabled = selecting) { selected = emptySet() }

    Column(Modifier.fillMaxSize()) {
        if (selecting) SelectionBar(visibleSelected.size, onCancel = { selected = emptySet() }, onAll = { selected = list.map { it.id }.toSet() }) { confirmDelete = true }
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
            item {
                OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    placeholder = { Text("Search merchant, amount, note") }, leadingIcon = { Icon(Icons.Default.Search, null) }, singleLine = true)
                Row(Modifier.padding(horizontal = 16.dp).padding(bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(onClick = { showImport = true }) { Icon(Icons.Default.UploadFile, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Import statement") }
                    OutlinedButton(onClick = { showAdd = true }) { Icon(Icons.Default.Edit, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Add cash") }
                    Spacer(Modifier.weight(1f))
                    Box {
                        var menu by remember { mutableStateOf(false) }
                        IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, "More options") }
                        DropdownMenu(menu, onDismissRequest = { menu = false }) {
                            DropdownMenuItem(text = { Text("Check for duplicates") }, leadingIcon = { Icon(Icons.Default.ContentCopy, null) },
                                onClick = { menu = false; vm.checkForDuplicates() })
                        }
                    }
                }
                LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    item { FilterChip(filter == null, { filter = null }, label = { Text("All") }) }
                    items(usedCats) { c -> FilterChip(filter == c, { filter = if (filter == c) null else c }, label = { Text("${c.emoji} ${c.label}") }) }
                }
            }
            if (all.isEmpty()) item { EmptyState("Nothing here yet", "Import a bank or UPI statement (PDF, Excel or CSV), or turn on SMS / notification reading in Privacy.") }
            txnDays(grouped, if (selecting) selected else null, onLongClick = { selected = selected + it }) { id ->
                if (selecting) selected = if (id in selected) selected - id else selected + id else open(id)
            }
        }
    }
    if (confirmDelete) DeleteTxnDialog(visibleSelected.size, onConfirm = { vm.deleteTxns(visibleSelected); selected = emptySet() }) { confirmDelete = false }
    if (showImport) ImportSheet(vm) { showImport = false }
    if (showAdd) AddManualDialog(vm) { showAdd = false }
}

/** Delete bar shown while rows are selected. */
@Composable
fun SelectionBar(count: Int, onCancel: () -> Unit, onAll: () -> Unit, onDelete: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.secondaryContainer) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onCancel) { Icon(Icons.Default.Close, "Cancel selection") }
            Text("$count selected", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            TextButton(onClick = onAll) { Text("All") }
            Button(onClick = onDelete, enabled = count > 0,
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError)) {
                Icon(Icons.Default.Delete, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Delete $count")
            }
        }
    }
}

/**
 * The day-grouped transaction list (Transactions tab, drill-downs). [selected] is non-null
 * while selecting; [onLongClick] starts it; [onClick] gets the row id.
 */
fun androidx.compose.foundation.lazy.LazyListScope.txnDays(grouped: Map<LocalDate, List<TxnEntity>>, selected: Set<Long>?, onLongClick: (Long) -> Unit, onClick: (Long) -> Unit) {
    grouped.forEach { (day, txns) ->
        item(key = "h$day") {
            Text(day.format(DAY_FMT), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 4.dp))
        }
        items(txns, key = { it.id }) { t ->
            TxnRow(t, selected = selected?.let { t.id in it }, onLongClick = { onLongClick(t.id) }) { onClick(t.id) }
        }
    }
}

fun groupByDay(list: List<TxnEntity>): Map<LocalDate, List<TxnEntity>> = list.groupBy { it.date() }

/** [selected] non-null while the list is in selection mode; [onLongClick] starts it. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun TxnRow(t: TxnEntity, selected: Boolean? = null, onLongClick: (() -> Unit)? = null, transparent: Boolean = false, onClick: () -> Unit) {
    val credit = t.direction == Direction.CREDIT
    val notMine = LocalAccountBook.current.isNotMine(t.accountLast4)
    val aiRead = t.id in LocalAiTxnIds.current
    ListItem(
        modifier = if (onLongClick != null) Modifier.combinedClickable(onClick = onClick, onLongClick = onLongClick, onLongClickLabel = "Select")
            else Modifier.clickable(onClick = onClick),
        colors = if (selected == true) ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.6f)) else if (transparent) ListItemDefaults.colors(containerColor = Color.Transparent) else ListItemDefaults.colors(),
        leadingContent = {
            if (selected != null) Checkbox(selected, onCheckedChange = null, Modifier.size(32.dp)) else CategoryDot(t.category)
        },
        headlineContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(Categorizer.displayName(t.counterparty), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                if (aiRead) AiBadge(Modifier.padding(start = 6.dp))
            }
        },
        supportingContent = {
            Text(buildString {
                append(t.category.label)
                if (t.kind == Kind.FAILED) append(" · Failed")
                if (t.excluded) append(" · Excluded")
                if (notMine) append(" · Not mine")
                if (t.timeKnown) append(" · " + Instant.ofEpochMilli(t.timestamp).atZone(ZoneId.systemDefault()).format(TIME_FMT))
            }, maxLines = 1)
        },
        trailingContent = {
            Text((if (credit) "+" else "") + Amounts.format(t.amountPaise), fontWeight = FontWeight.SemiBold,
                color = when { t.kind == Kind.FAILED || t.excluded || notMine -> MaterialTheme.colorScheme.outline; credit -> MaterialTheme.colorScheme.secondary; else -> MaterialTheme.colorScheme.onSurface })
        },
    )
}

private val STATEMENT_MIME_TYPES = arrayOf(
    "application/pdf",
    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
    "application/vnd.ms-excel",
    "text/csv", "text/comma-separated-values", "application/csv", "text/plain",
    // Some file managers and mail apps label downloads generically.
    "application/octet-stream",
)

/** Asks for the password of a locked PDF statement, then retries the import. */
@Composable
fun PdfPasswordDialog(vm: AppViewModel) {
    val req by vm.pdfPassword.collectAsState()
    val r = req ?: return
    var password by remember(r) { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = vm::cancelPdfPassword,
        title = { Text("Statement password") },
        text = {
            Column {
                Text(
                    if (r.wrongPassword) "That password didn't open the PDF. Try again."
                    else "This PDF is password-protected. Banks often use your date of birth (DDMMYYYY) or customer ID; check the email it came with.",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (r.wrongPassword) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(password, { password = it }, label = { Text("Password") },
                    visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), singleLine = true, isError = r.wrongPassword)
                Text("Used once to open the file; not saved.", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = { TextButton(enabled = password.isNotEmpty(), onClick = { vm.submitPdfPassword(password) }) { Text("Open") } },
        dismissButton = { TextButton(onClick = vm::cancelPdfPassword) { Text("Cancel") } },
    )
}

@Composable
fun ImportIssueDialog(vm: AppViewModel, open: (Overlay) -> Unit) {
    val issue by vm.importIssue.collectAsState()
    val i = issue ?: return
    val context = androidx.compose.ui.platform.LocalContext.current
    var copied by remember(i) { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = vm::clearImportIssue,
        title = { Text("Statement import") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(i.message, style = MaterialTheme.typography.bodyMedium)
                if (i.lines.isNotEmpty()) {
                    Spacer(Modifier.height(12.dp))
                    Text("Skipped lines", style = MaterialTheme.typography.labelLarge)
                    i.lines.take(20).forEach { Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 6.dp)) }
                    if (i.lines.size > 20) Text("and ${i.lines.size - 20} more", style = MaterialTheme.typography.bodySmall)
                }
                if (i.layoutReport != null) {
                    Spacer(Modifier.height(12.dp))
                    Text("To help fix this, copy the layout report and send it to the developer. Names are replaced by letters and every number by 9. It is only copied; nothing is sent.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    TextButton(onClick = {
                        context.getSystemService(android.content.ClipboardManager::class.java)
                            .setPrimaryClip(android.content.ClipData.newPlainText("Paisa Lens layout report", i.layoutReport))
                        copied = true
                    }) { Text(if (copied) "Copied" else "Copy layout report") }
                }
            }
        },
        confirmButton = { TextButton(onClick = vm::clearImportIssue) { Text("Done") } },
        dismissButton = i.reconcile?.let { r -> { TextButton(onClick = { vm.clearImportIssue(); open(r) }) { Text("Reconcile") } } },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ImportSheet(vm: AppViewModel, onDismiss: () -> Unit) {
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        // The account is asked after the file is read (preselected when the statement names it).
        if (uri != null) vm.importStatement(uri, null)
        onDismiss()
    }
    val mbox = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) vm.importMbox(uri)
        onDismiss()
    }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.padding(horizontal = 24.dp).padding(bottom = 32.dp).verticalScroll(rememberScrollState())) {
            Text("Import a statement", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(8.dp))
            Text("Import Google Pay, PhonePe, Paytm and bank statements (PDF, Excel or CSV). Password-protected PDFs ask for the password. The file is read on this phone; rows already known are matched, not doubled.",
                style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(12.dp))
            Text("After choosing the file you'll pick which of your accounts it's for.", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(12.dp))
            Button(onClick = { picker.launch(STATEMENT_MIME_TYPES) },
                modifier = Modifier.fillMaxWidth()) { Icon(Icons.Default.FolderOpen, null); Spacer(Modifier.width(8.dp)); Text("Choose file") }
            Spacer(Modifier.height(20.dp))
            HorizontalDivider()
            Spacer(Modifier.height(16.dp))
            Text("Import old emails", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(4.dp))
            Text("One time: in Gmail, label your bank and shop emails, then export that label at takeout.google.com (Mail only). Pick the .zip or .mbox here. Only bank alerts and order confirmations are kept; nothing leaves this phone.",
                style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(8.dp))
            OutlinedButton(onClick = { mbox.launch(arrayOf("application/mbox", "application/zip", "application/x-zip-compressed", "application/octet-stream", "text/plain")) },
                modifier = Modifier.fillMaxWidth()) { Icon(Icons.Default.Email, null); Spacer(Modifier.width(8.dp)); Text("Choose Takeout file") }
            Spacer(Modifier.height(16.dp))
            Text("Orders: share an order confirmation email (Amazon, Flipkart, Swiggy…) to Paisa Lens from your mail app. It's linked to its payment, never counted twice.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun AddManualDialog(vm: AppViewModel, onDismiss: () -> Unit) {
    var amount by remember { mutableStateOf("") }
    var who by remember { mutableStateOf("") }
    var credit by remember { mutableStateOf(false) }
    val paise = Amounts.toPaise(amount)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add a cash payment") },
        text = {
            Column {
                OutlinedTextField(amount, { amount = it.filter { c -> c.isDigit() || c == '.' } }, label = { Text("Amount (₹)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), singleLine = true)
                OutlinedTextField(who, { who = it }, label = { Text("Paid to / received from") }, singleLine = true)
                Row(verticalAlignment = Alignment.CenterVertically) { Checkbox(credit, { credit = it }); Text("Money received") }
            }
        },
        confirmButton = {
            TextButton(enabled = paise != null && paise > 0, onClick = {
                vm.addManual(paise!!, if (credit) Direction.CREDIT else Direction.DEBIT, who, System.currentTimeMillis()); onDismiss()
            }) { Text("Add") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TxnDetailScreen(vm: AppViewModel, id: Long, open: (Overlay) -> Unit, close: () -> Unit) {
    val t by vm.observeTxn(id).collectAsState(initial = null)
    val records by vm.observeRecords(id).collectAsState(initial = emptyList())
    val txn = t ?: return
    var pickCategory by remember { mutableStateOf(false) }
    var note by remember(txn.id) { mutableStateOf(txn.note ?: "") }
    // Saved on the way out too (Back, another screen, leaving the app), so a typed note is never lost.
    val saveNote by rememberUpdatedState { if (note.trim() != (txn.note ?: "")) vm.setNote(txn.id, note.trim()) }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { saveNote() }
    DisposableEffect(txn.id) { onDispose { saveNote() } }
    var confirmDelete by remember { mutableStateOf(false) }
    var sharing by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            CategoryDot(txn.category)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(Categorizer.displayName(txn.counterparty), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Text(Instant.ofEpochMilli(txn.timestamp).atZone(ZoneId.systemDefault()).let { it.format(DAY_FMT) + if (txn.timeKnown) " · " + it.format(TIME_FMT) else "" },
                    style = MaterialTheme.typography.bodySmall)
            }
            IconButton(onClick = { saveNote(); sharing = true }) { Icon(Icons.Default.Share, "Share this transaction") }
        }
        Spacer(Modifier.height(12.dp))
        Text((if (txn.direction == Direction.CREDIT) "+" else "−") + Amounts.format(txn.amountPaise), style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.Bold)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AssistChip(onClick = { pickCategory = true }, label = { Text("${txn.category.emoji} ${txn.category.label}") }, trailingIcon = { Icon(Icons.Default.Edit, null, Modifier.size(16.dp)) })
            AssistChip(onClick = {}, label = { Text(txn.channel.name.replace("NETBANKING", "Net banking")) })
            if (txn.accountLast4 != null) {
                val book = LocalAccountBook.current
                AssistChip(onClick = {}, label = { Text(book.fullName(txn.accountLast4) + if (book.isNotMine(txn.accountLast4)) " · Not mine" else "", maxLines = 1, overflow = TextOverflow.Ellipsis) })
            }
            if (txn.kind != Kind.PAYMENT) AssistChip(onClick = {}, label = { Text(txn.kind.name.lowercase().replace('_', ' ').replaceFirstChar { it.uppercase() }) })
            if (txn.transferPeerId != null && txn.category != Category.TRANSFER) AssistChip(onClick = {}, label = { Text("Own-account transfer") })
        }
        if (txn.ref != null) Text("Reference ${txn.ref}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(12.dp))
        WhyThisSection(vm, txn, records, open) { pickCategory = true }
        Spacer(Modifier.height(12.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Count in my spending")
                Text("Turn off for things like money you'll get back.", style = MaterialTheme.typography.bodySmall)
            }
            Switch(!txn.excluded, { vm.setExcluded(txn.id, !it) })
        }
        OutlinedTextField(note, { note = it }, Modifier.fillMaxWidth().padding(top = 8.dp), label = { Text("Note") },
            trailingIcon = { if (note != (txn.note ?: "")) IconButton(onClick = { saveNote() }) { Icon(Icons.Default.Check, "Save note") } })

        val aiHashes by vm.aiHashes.collectAsState()
        SectionTitle("Seen in ${records.size} place${if (records.size > 1) "s" else ""}")
        Text("Paisa Lens combined these into one transaction. If one is a different payment, separate it.", style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        records.forEach { r ->
            OutlinedCard(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                Column(Modifier.padding(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(when (r.source) { Source.SMS -> "SMS · ${r.sender}"; Source.NOTIFICATION -> "Notification · ${NotificationParser.APPS[r.sender] ?: r.sender}"
                            Source.STATEMENT -> "Statement · ${r.sender}"; Source.ORDER -> "Order · ${r.sender}"; Source.MANUAL -> "Added by you" },
                            style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
                        if (records.size > 1) TextButton(onClick = { vm.unmerge(r.id) }) { Text("Separate") }
                    }
                    if (r.rawHash in aiHashes) Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(bottom = 4.dp)) {
                        AiBadge(); Spacer(Modifier.width(6.dp)); Text("Read by on-device AI", style = MaterialTheme.typography.labelMedium)
                    }
                    Text(r.raw, style = MaterialTheme.typography.bodySmall, maxLines = 6, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        Spacer(Modifier.height(24.dp))
        OutlinedButton(onClick = { confirmDelete = true }, modifier = Modifier.fillMaxWidth(),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
            border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f))) {
            Icon(Icons.Default.Delete, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("Delete")
        }
        Spacer(Modifier.height(32.dp))
    }
    if (pickCategory) CategoryPicker(txn, vm) { pickCategory = false }
    if (sharing) ShareSheet({ ShareContent.of(txn, it) }) { sharing = false }
    if (confirmDelete) DeleteTxnDialog(1, onConfirm = { vm.deleteTxns(listOf(txn.id)); close() }) { confirmDelete = false }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun CategoryPicker(t: TxnEntity, vm: AppViewModel, onDismiss: () -> Unit) {
    var applyAll by remember { mutableStateOf(true) }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.padding(horizontal = 20.dp).padding(bottom = 32.dp)) {
            Text("Category", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            if (!t.counterparty.isNullOrBlank()) Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(applyAll, { applyAll = it }); Text(Categorizer.displayName(t.counterparty).let { if (t.direction == Direction.CREDIT) "Use for all money received from $it" else "Use for all payments to $it" })
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Category.entries.forEach { c ->
                    FilterChip(t.category == c, { vm.setCategory(t.id, c, applyAll); onDismiss() }, label = { Text("${c.emoji} ${c.label}") })
                }
            }
        }
    }
}

@Composable
fun ReviewScreen(vm: AppViewModel) {
    val reviews by vm.reviews.collectAsState()
    val txns by vm.txns.collectAsState()
    val hints by vm.reviewHints.collectAsState()
    val looking by vm.aiPairsRunning.collectAsState()
    val byId = remember(txns) { txns.associateBy { it.id } }
    // Likely-same first once the on-device AI has looked.
    val ordered = remember(reviews, hints) { AiPairHint.order(reviews) { hints[it.id] } }
    LaunchedEffect(Unit) { vm.judgePairs() }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp)) {
        if (reviews.isEmpty()) item { EmptyState("All clear", "No possible duplicates to check.") }
        if (looking) item(key = "ai") {
            Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp); Spacer(Modifier.width(8.dp))
                Text("On-device AI is looking…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f))
                TextButton(onClick = vm::cancelPairs) { Text("Cancel") }
            }
        }
        // Never answer for the user: a card whose rows aren't loaded yet just waits.
        items(ordered, key = { it.id }) { r ->
            val a = byId[r.otherTxnId] ?: return@items
            val b = byId[r.txnId] ?: return@items
            ReviewCard(r, a, b, hints[r.id]?.text) { vm.resolve(r, it) }
        }
    }
}

/** One "Same payment?" question, with the on-device AI's hint when it has one. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ReviewCard(r: ReviewEntity, a: TxnEntity, b: TxnEntity, hint: String?, onAnswer: (Boolean) -> Unit) {
    fun at(t: TxnEntity) = Instant.ofEpochMilli(t.timestamp).atZone(ZoneId.systemDefault()).let {
        it.format(DAY_FMT) + if (t.timeKnown) ", " + it.format(TIME_FMT) else ""
    }
    ElevatedCard(Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
        Column(Modifier.padding(16.dp)) {
            Text(if (r.asTransfer) "Is this a transfer between your own accounts?" else "Are these the same payment?",
                style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(4.dp))
            TxnRow(a, transparent = true) {}
            TxnRow(b, transparent = true) {}
            Text("${at(a)}  and  ${at(b)}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (hint != null) Surface(color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.6f), shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
                Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.AutoAwesome, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(8.dp))
                    Text(hint, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium, color = MaterialTheme.colorScheme.onPrimaryContainer)
                }
            }
            FlowRow(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { onAnswer(true) }) { Text(if (r.asTransfer) "Yes, a transfer" else "Yes, combine") }
                OutlinedButton(onClick = { onAnswer(false) }) { Text(if (r.asTransfer) "No" else "No, keep both") }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun UnparsedScreen(vm: AppViewModel) {
    val list by vm.unparsed.collectAsState()
    val status by vm.aiStatus.collectAsState()
    val enabled by vm.aiEnabled.collectAsState()
    val results by vm.aiResults.collectAsState()
    val progress by vm.aiProgress.collectAsState()
    var editing by remember { mutableStateOf<Pair<Long, ParsedRecord>?>(null) }
    LaunchedEffect(Unit) { vm.refreshAiStatus() }
    // Unsupported phones (and the switch off) simply show no AI options.
    val ai = AiUi.showActions(status, enabled)
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp)) {
        item {
            Text("Messages from banks that looked like money movements but didn't match a known format. They are not counted. " +
                "Formats improve with app updates.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (ai && list.isNotEmpty()) item(key = "ai") {
            Card(Modifier.fillMaxWidth().padding(top = 12.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
                Row(Modifier.padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.AutoAwesome, null)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        val p = progress
                        Text(if (p != null) "Reading ${p.first + 1} of ${p.second}…" else "Read with on-device AI", style = MaterialTheme.typography.titleSmall)
                        Text("Gemini Nano, on this phone. Nothing is sent anywhere. You check each result before it's added.", style = MaterialTheme.typography.bodySmall)
                    }
                    if (progress != null) TextButton(onClick = vm::cancelAi) { Text("Cancel") }
                    else TextButton(onClick = { vm.readAllWithAi(list) }) { Text("Read all") }
                }
            }
        }
        if (list.isEmpty()) item { EmptyState("Nothing skipped", "Every bank message so far was understood.") }
        items(list, key = { it.id }) { u ->
            OutlinedCard(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                Column(Modifier.padding(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(u.sender, style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
                        TextButton(onClick = { vm.dismissUnparsed(u.id) }) { Text("Dismiss") }
                    }
                    Text(u.body, style = MaterialTheme.typography.bodySmall)
                    if (ai) when (val r = results[u.id]) {
                        null -> TextButton(onClick = { vm.readWithAi(u) }, enabled = progress == null, contentPadding = PaddingValues(horizontal = 0.dp)) {
                            Icon(Icons.Default.AutoAwesome, null, Modifier.size(16.dp)); Spacer(Modifier.width(6.dp)); Text("Read with on-device AI")
                        }
                        AppViewModel.AiResult.Reading -> Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp); Spacer(Modifier.width(8.dp))
                            Text("Reading on this phone…", style = MaterialTheme.typography.bodySmall)
                        }
                        is AppViewModel.AiResult.Rejected -> Text("AI: ${r.reason}. Not added.", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
                        is AppViewModel.AiResult.Read -> Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
                            Column(Modifier.padding(start = 12.dp, top = 8.dp, end = 4.dp)) {
                                Text(r.preview, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    TextButton(onClick = { vm.addAiRead(u.id) }) { Text("Add") }
                                    TextButton(onClick = { vm.notATransaction(u.id) }) { Text("Not a transaction") }
                                    TextButton(onClick = { editing = u.id to r.record }) { Text("Edit") }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    editing?.let { (id, rec) -> EditAiDialog(rec, onDismiss = { editing = null }) { vm.addAiRead(id, it); editing = null } }
}

/** Edit what the model read before adding it (amount, who, direction). */
@Composable
private fun EditAiDialog(r: ParsedRecord, onDismiss: () -> Unit, onAdd: (ParsedRecord) -> Unit) {
    var amount by remember(r) { mutableStateOf("${r.amountPaise / 100}.${"%02d".format(java.util.Locale.ROOT, r.amountPaise % 100)}") }
    var who by remember(r) { mutableStateOf(r.counterparty ?: "") }
    var credit by remember(r) { mutableStateOf(r.direction == Direction.CREDIT) }
    val paise = Amounts.toPaise(amount)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Edit before adding") },
        text = {
            Column {
                OutlinedTextField(amount, { amount = it.filter { c -> c.isDigit() || c == '.' } }, label = { Text("Amount (₹)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), singleLine = true)
                OutlinedTextField(who, { who = it.take(40) }, label = { Text("Paid to / received from") }, singleLine = true)
                Row(verticalAlignment = Alignment.CenterVertically) { Checkbox(credit, { credit = it }); Text("Money received") }
            }
        },
        confirmButton = {
            TextButton(enabled = paise != null && paise > 0, onClick = {
                onAdd(r.copy(amountPaise = paise!!, counterparty = who.trim().ifEmpty { null }, direction = if (credit) Direction.CREDIT else Direction.DEBIT))
            }) { Text("Add") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** Transactions with a record read by on-device AI, for the "AI" badge in rows. */
val LocalAiTxnIds = staticCompositionLocalOf<Set<Long>> { emptySet() }

@Composable
fun AiBadge(modifier: Modifier = Modifier) {
    Surface(color = MaterialTheme.colorScheme.tertiaryContainer, shape = MaterialTheme.shapes.extraSmall, modifier = modifier) {
        Text("AI", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp),
            color = MaterialTheme.colorScheme.onTertiaryContainer)
    }
}
