package com.shubhamy.paisalens.ui

import android.Manifest
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.shubhamy.paisalens.BuildConfig
import com.shubhamy.paisalens.app
import com.shubhamy.paisalens.core.AiStatus
import com.shubhamy.paisalens.core.AiUi
import com.shubhamy.paisalens.core.Source
import com.shubhamy.paisalens.ingest.Alerts

@Composable
fun PrivacyScreen(vm: AppViewModel, onRequestLock: (() -> Unit) -> Unit, onWiped: () -> Unit, open: (Overlay) -> Unit) {
    val ctx = LocalContext.current
    val counts by vm.sourceCounts.collectAsState()
    val txns by vm.txns.collectAsState()
    val unparsed by vm.unparsed.collectAsState()
    val money by vm.money.collectAsState()
    val month by vm.month.collectAsState()
    val reviews by vm.reviews.collectAsState()
    val scanResult by vm.scanResult.collectAsState()
    var lock by remember { mutableStateOf(ctx.app.prefs.lockEnabled) }
    var passFor by remember { mutableStateOf<String?>(null) } // "export" | "restore"
    var pendingUri by remember { mutableStateOf<Uri?>(null) }
    var confirmWipe by remember { mutableStateOf(false) }

    val createBackup = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri -> if (uri != null) { pendingUri = uri; passFor = "export" } }
    val openBackup = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) { pendingUri = uri; passFor = "restore" } }
    val createPdf = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")) { uri -> if (uri != null) vm.exportPdf(uri, month) }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(20.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.WifiOff, null); Spacer(Modifier.width(10.dp))
                    Text("This app has no internet access", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                }
                Spacer(Modifier.height(6.dp))
                Text("Paisa Lens is built without the internet permission, so it can't upload, sync or phone home. Anything you share goes only to the app you pick. No ads, no trackers, no analytics, no account.",
                    style = MaterialTheme.typography.bodySmall)
                Row(Modifier.padding(top = 8.dp)) {
                    OutlinedButton(onClick = { ctx.openAppInfo() }, Modifier.padding(end = 8.dp)) { Text("App info") }
                    OutlinedButton(onClick = { ctx.openUrl(SOURCE_URL) }) { Text("Source code") }
                }
            }
        }

        SectionTitle("App version")
        UpdateRow()

        SectionTitle("Sources")
        SmsPermissionCard(vm)
        if (ctx.hasSms()) TextButton(onClick = { ctx.openAppInfo() }) { Text("Turn off SMS access (App info → Permissions)") }
        NotificationAccessCard()

        SectionTitle("Your accounts")
        ListItem(headlineContent = { Text("My accounts") }, supportingContent = { Text("Name your accounts, say what each one is, and mark family members' accounts as not yours") },
            leadingContent = { Icon(Icons.Default.ManageAccounts, null) }, trailingContent = { Icon(Icons.Default.ChevronRight, null) },
            modifier = Modifier.clickable { open(Overlay.Accounts) })

        SectionTitle("What's stored on this phone")
        val bySource = counts.associate { it.source to it.n }
        ListItem(headlineContent = { Text("${txns.size} transactions") },
            supportingContent = { Text("From ${bySource[Source.SMS] ?: 0} SMS, ${bySource[Source.NOTIFICATION] ?: 0} notifications, ${bySource[Source.STATEMENT] ?: 0} statement rows, ${bySource[Source.ORDER] ?: 0} orders") },
            leadingContent = { Icon(Icons.Default.Storage, null) })
        ListItem(headlineContent = { Text("Encrypted database") }, supportingContent = { Text("AES-256 (SQLCipher), key held in Android Keystore. Excluded from Google backup.") },
            leadingContent = { Icon(Icons.Default.EnhancedEncryption, null) })
        ListItem(headlineContent = { Text("Check for duplicates") },
            supportingContent = { Text("Looks again for payments counted twice. Only ones the bank balance proves are merged; the rest you decide.") },
            leadingContent = { Icon(Icons.Default.ContentCopy, null) }, modifier = Modifier.clickable { vm.checkForDuplicates() })
        scanResult?.let { found ->
            Row(Modifier.fillMaxWidth().padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.CheckCircle, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.secondary)
                Spacer(Modifier.width(8.dp))
                Text(found, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
                if (reviews.isNotEmpty()) TextButton(onClick = { open(Overlay.Review) }) { Text("Review") }
            }
        }
        if (unparsed.isNotEmpty()) ListItem(headlineContent = { Text("${unparsed.size} skipped bank messages") }, supportingContent = { Text("Not understood, not counted. Tap to see.") },
            leadingContent = { Icon(Icons.Default.HelpOutline, null) }, modifier = Modifier.padding(0.dp).let { it }, trailingContent = {
                TextButton(onClick = { open(Overlay.Unparsed) }) { Text("View") } })
        // Everything hidden or dismissed, in one place, so it can always be shown again.
        val hidden = money.hiddenUpcoming.map { HiddenRow(it.dismissal.key, it.title, it.detail) } +
            money.hiddenCards.map { HiddenRow(it.key, it.title, "Hidden card") } + money.hiddenAccounts.map { HiddenRow(it.key, it.title, "Hidden account") }
        HiddenItemsRow("Hidden or dismissed", hidden, vm::showAgain)

        SectionTitle("On-device AI")
        AiSection(vm)

        SectionTitle("Security")
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.Fingerprint, null); Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) { Text("App lock"); Text("Ask for fingerprint, face or screen lock", style = MaterialTheme.typography.bodySmall) }
            Switch(lock, { on -> if (on) onRequestLock { ctx.app.prefs.lockEnabled = true; lock = true } else onRequestLock { ctx.app.prefs.lockEnabled = false; lock = false } })
        }

        SectionTitle("Reminders")
        BillRemindersRow(vm)

        SectionTitle("Your data, your files")
        ListItem(headlineContent = { Text("Monthly report (PDF)") }, supportingContent = { Text("${month.label()}, saved where you choose") },
            leadingContent = { Icon(Icons.Default.PictureAsPdf, null) }, trailingContent = { TextButton(onClick = { createPdf.launch("PaisaLens-${month}.pdf") }) { Text("Save") } })
        ListItem(headlineContent = { Text("Encrypted backup") }, supportingContent = { Text("A passphrase-protected file you keep: use it to move phones.") },
            leadingContent = { Icon(Icons.Default.Backup, null) }, trailingContent = { TextButton(onClick = { createBackup.launch("PaisaLens-backup.plb") }) { Text("Export") } })
        ListItem(headlineContent = { Text("Restore backup") }, supportingContent = { Text("Replaces what's on this phone") },
            leadingContent = { Icon(Icons.Default.Restore, null) }, trailingContent = { TextButton(onClick = { openBackup.launch(arrayOf("*/*")) }) { Text("Restore") } })
        Spacer(Modifier.height(8.dp))
        OutlinedButton(onClick = { confirmWipe = true }, colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error), modifier = Modifier.fillMaxWidth()) {
            Icon(Icons.Default.DeleteForever, null); Spacer(Modifier.width(8.dp)); Text("Wipe all data")
        }

        SectionTitle("About")
        Text("Paisa Lens ${BuildConfig.VERSION_NAME} · open source (MIT)", style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = { ctx.openUrl("https://shubham-yadav-git.github.io/paisa-lens/privacy.html") }) { Text("Privacy policy") }
        Spacer(Modifier.height(32.dp))
    }

    passFor?.let { mode ->
        PassphraseDialog(confirm = mode == "export", onDismiss = { passFor = null }) { pass ->
            val uri = pendingUri ?: return@PassphraseDialog
            if (mode == "export") vm.exportBackup(uri, pass) else vm.restoreBackup(uri, pass)
            passFor = null
        }
    }
    if (confirmWipe) AlertDialog(
        onDismissRequest = { confirmWipe = false },
        title = { Text("Wipe all data?") },
        text = { Text("Every transaction, rule and budget on this phone is deleted, along with the encryption key. This can't be undone unless you have a backup file.") },
        confirmButton = { TextButton(onClick = { confirmWipe = false; vm.wipeAll(onWiped) }) { Text("Wipe", color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton(onClick = { confirmWipe = false }) { Text("Cancel") } },
    )
}

@Composable
private fun PassphraseDialog(confirm: Boolean, onDismiss: () -> Unit, onOk: (CharArray) -> Unit) {
    var p1 by remember { mutableStateOf("") }
    var p2 by remember { mutableStateOf("") }
    val ok = p1.length >= 8 && (!confirm || p1 == p2)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (confirm) "Choose a passphrase" else "Backup passphrase") },
        text = {
            Column {
                if (confirm) Text("At least 8 characters. There's no way to recover it if you forget.", style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(p1, { p1 = it }, label = { Text("Passphrase") }, visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), singleLine = true)
                if (confirm) OutlinedTextField(p2, { p2 = it }, label = { Text("Repeat") }, visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), singleLine = true)
            }
        },
        confirmButton = { TextButton(enabled = ok, onClick = { onOk(p1.toCharArray()) }) { Text("OK") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun BillRemindersRow(vm: AppViewModel) {
    val ctx = LocalContext.current
    val on by vm.billReminders.collectAsState()
    var allowed by remember { mutableStateOf(Alerts.canNotify(ctx)) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed = it; if (it) vm.notificationsAllowed() }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Default.NotificationsActive, null); Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text("Bill reminders")
            Text("Card due dates 3 days and 1 day before, and regular bills over ₹100 the day before. Worked out on this phone.", style = MaterialTheme.typography.bodySmall)
        }
        Switch(on, { v ->
            vm.setBillReminders(v)
            if (v && !allowed && Build.VERSION.SDK_INT >= 33) ask.launch(Manifest.permission.POST_NOTIFICATIONS)
        })
    }
    if (on && !allowed && Build.VERSION.SDK_INT >= 33) {
        TextButton(onClick = { ask.launch(Manifest.permission.POST_NOTIFICATIONS) }) { Text("Allow notifications so reminders can show") }
    }
}

/** Status as reported by the OS, the switch, and the privacy line. */
@Composable
private fun AiSection(vm: AppViewModel) {
    val status by vm.aiStatus.collectAsState()
    val enabled by vm.aiEnabled.collectAsState()
    LaunchedEffect(Unit) { vm.refreshAiStatus() }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Default.AutoAwesome, null); Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text("Read skipped messages")
            Text(AiUi.statusText(status), style = MaterialTheme.typography.bodySmall,
                color = if (status == AiStatus.AVAILABLE) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (status != AiStatus.UNAVAILABLE) Switch(enabled, vm::setAiEnabled)
    }
    Text("Offers to read messages the app couldn't understand, and hints on possible duplicates. You decide; it never adds or merges by itself. " +
        "Runs on this phone with Gemini Nano. Nothing is sent anywhere.", style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 40.dp, top = 4.dp))
    if (status == AiStatus.DOWNLOADABLE && enabled) TextButton(onClick = vm::downloadAiModel, modifier = Modifier.padding(start = 28.dp)) { Text("Get the model (downloaded by Android)") }
}
