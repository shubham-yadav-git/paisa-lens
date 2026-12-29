package com.shubhamy.paisalens.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.shubhamy.paisalens.app
import com.shubhamy.paisalens.ingest.PaymentNotificationListener

const val SOURCE_URL = "https://github.com/shubham-yadav-git/paisa-lens"

fun Context.openAppInfo() = startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
fun Context.openNotificationAccess() = startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
/** Opens in the user's browser; Paisa Lens itself has no network access. */
fun Context.openUrl(url: String) = runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
fun Context.hasSms() = ContextCompat.checkSelfPermission(this, Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED

@Composable
fun OnboardingScreen(vm: AppViewModel, onRequestLock: (() -> Unit) -> Unit, onDone: () -> Unit) {
    var step by rememberSaveable { mutableIntStateOf(0) }
    Scaffold { pad ->
        // A fresh scroll state per step, so each step starts at the top.
        val scroll = key(step) { rememberScrollState() }
        Column(Modifier.padding(pad).fillMaxSize().verticalScroll(scroll).padding(24.dp)) {
            when (step) {
                0 -> PrivacyPromise()
                1 -> ChooseSources(vm)
                else -> FinishSetup(onRequestLock)
            }
            Spacer(Modifier.weight(1f))
            Spacer(Modifier.height(24.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                repeat(3) { i ->
                    Surface(Modifier.padding(end = 6.dp).size(if (i == step) 22.dp else 8.dp, 8.dp), shape = MaterialTheme.shapes.small,
                        color = if (i == step) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant) {}
                }
                Spacer(Modifier.weight(1f))
                if (step > 0) TextButton(onClick = { step-- }) { Text("Back") }
                Button(onClick = { if (step < 2) step++ else onDone() }) { Text(if (step < 2) "Continue" else "Start") }
            }
        }
    }
}

@Composable
private fun PrivacyPromise() {
    val ctx = LocalContext.current
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
        Spacer(Modifier.height(16.dp))
        LensMark(88.dp)
        Spacer(Modifier.height(20.dp))
        Text("Your money patterns.\nYour phone only.", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
        Spacer(Modifier.height(10.dp))
        PrivacyTag()
    }
    Spacer(Modifier.height(24.dp))
    Promise(Icons.Default.WifiOff, "No internet permission", "Paisa Lens is built without network access. It cannot send your data anywhere, even if it wanted to.")
    Promise(Icons.Default.PersonOff, "No account, no sign-up", "There is no server and nothing to log in to.")
    Promise(Icons.Default.Block, "No ads, no trackers, no analytics", "No third-party SDKs that watch you.")
    Promise(Icons.Default.EnhancedEncryption, "Encrypted on this phone", "Your transactions are stored in an encrypted database. Excluded from cloud backup.")
    Promise(Icons.Default.Code, "Open source", "Anyone can read the code and check these promises.")
    Spacer(Modifier.height(12.dp))
    Text("Verify it yourself", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
    Text("On Google Play, About this app → App permissions has no \"full network access\". " +
        "In App info, Mobile data & Wi-Fi usage stays at 0 B.",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Row {
        OutlinedButton(onClick = { ctx.openAppInfo() }, modifier = Modifier.padding(top = 8.dp, end = 8.dp)) { Text("Open App info") }
        OutlinedButton(onClick = { ctx.openUrl(SOURCE_URL) }, modifier = Modifier.padding(top = 8.dp)) { Text("Source code") }
    }
}

@Composable
private fun Promise(icon: ImageVector, title: String, body: String) {
    Row(Modifier.padding(vertical = 8.dp)) {
        Icon(icon, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 2.dp).size(22.dp))
        Spacer(Modifier.width(14.dp))
        Column {
            Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Text(body, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
fun SmsPermissionCard(vm: AppViewModel) {
    val ctx = LocalContext.current
    var granted by remember { mutableStateOf(ctx.hasSms() && ctx.app.prefs.smsEnabled) }
    val scanning by vm.scanning.collectAsState()
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        val ok = res[Manifest.permission.READ_SMS] == true
        ctx.app.prefs.smsEnabled = ok
        granted = ok
        if (ok) vm.scanSms()
    }
    SourceCard(
        icon = Icons.Default.Sms, title = "Bank & UPI SMS", badge = "Most complete",
        reads = "Only messages from bank and payment senders (like AD-HDFCBK): debits, credits, refunds.",
        never = "Messages from people are skipped unread. OTPs and promotions from banks are checked on this phone, then dropped.",
        action = {
            when {
                scanning -> Row(verticalAlignment = Alignment.CenterVertically) { CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp); Spacer(Modifier.width(8.dp)); Text("Reading bank messages…") }
                granted -> Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.CheckCircle, null, tint = MaterialTheme.colorScheme.secondary); Spacer(Modifier.width(6.dp)); Text("On")
                    Spacer(Modifier.width(12.dp)); TextButton(onClick = { vm.scanSms() }) { Text("Scan again") }
                }
                else -> Button(onClick = { launcher.launch(arrayOf(Manifest.permission.READ_SMS, Manifest.permission.RECEIVE_SMS)) }) { Text("Allow SMS access") }
            }
        },
    )
}

@Composable
fun NotificationAccessCard() {
    val ctx = LocalContext.current
    var enabled by remember { mutableStateOf(PaymentNotificationListener.isEnabled(ctx)) }
    LifecycleResumeEffect(Unit) { enabled = PaymentNotificationListener.isEnabled(ctx); onPauseOrDispose {} }
    SourceCard(
        icon = Icons.Default.NotificationsActive, title = "Payment app notifications", badge = "Real-time",
        reads = "Payment confirmations from PhonePe, Google Pay, Paytm, CRED, BHIM, Amazon Pay, plus bank alerts and order emails shown by Gmail, Outlook or Yahoo Mail (switch below).",
        never = "Chats, social and every other notification, and any email that isn't a bank alert or an order. They are dropped immediately.",
        action = {
            if (enabled) Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.CheckCircle, null, tint = MaterialTheme.colorScheme.secondary); Spacer(Modifier.width(6.dp)); Text("On")
                Spacer(Modifier.width(12.dp)); TextButton(onClick = { ctx.openNotificationAccess() }) { Text("Manage") }
            } else Button(onClick = { ctx.openNotificationAccess() }) { Text("Turn on in Settings") }
            var email by remember { mutableStateOf(ctx.app.prefs.emailNotifications) }
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp)) {
                Column(Modifier.weight(1f)) {
                    Text("Bank & order emails", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                    Text("From email notifications. Old emails: Transactions → Import → Google Takeout.", style = MaterialTheme.typography.bodySmall)
                }
                Switch(email, { email = it; ctx.app.prefs.emailNotifications = it })
            }
        },
    )
}

@Composable
fun SourceCard(icon: ImageVector, title: String, badge: String?, reads: String, never: String, action: @Composable () -> Unit) {
    ElevatedCard(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(icon, null, tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(10.dp))
                Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                if (badge != null) AssistChip(onClick = {}, label = { Text(badge) }, enabled = false)
            }
            Spacer(Modifier.height(8.dp))
            Text("What we read", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            Text(reads, style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(6.dp))
            Text("What we never read", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.tertiary)
            Text(never, style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(10.dp))
            action()
        }
    }
}

@Composable
private fun ChooseSources(vm: AppViewModel) {
    Text("Where should Paisa Lens look?", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
    Text("Everything is optional. Each source is read on this phone and nothing is uploaded. You can change these any time in Privacy.",
        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Spacer(Modifier.height(12.dp))
    SmsPermissionCard(vm)
    NotificationAccessCard()
    SourceCard(Icons.Default.Description, "Statements & orders", null,
        reads = "Only files you pick (bank/UPI statement CSV) and order emails you share into the app.",
        never = "Nothing in the background. No file access beyond what you choose.",
        action = { Text("Available from the Transactions screen.", style = MaterialTheme.typography.bodySmall) })
}

@Composable
private fun FinishSetup(onRequestLock: (() -> Unit) -> Unit) {
    val ctx = LocalContext.current
    var lock by remember { mutableStateOf(ctx.app.prefs.lockEnabled) }
    val notifLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    Text("Last bits", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
    Spacer(Modifier.height(12.dp))
    ElevatedCard(Modifier.fillMaxWidth()) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.Fingerprint, null, tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text("App lock", style = MaterialTheme.typography.titleMedium)
                Text("Fingerprint, face or screen lock to open the app.", style = MaterialTheme.typography.bodySmall)
            }
            Switch(checked = lock, onCheckedChange = { on ->
                if (on) onRequestLock { ctx.app.prefs.lockEnabled = true; lock = true } else { ctx.app.prefs.lockEnabled = false; lock = false }
            })
        }
    }
    if (Build.VERSION.SDK_INT >= 33) {
        Spacer(Modifier.height(8.dp))
        ElevatedCard(Modifier.fillMaxWidth()) {
            Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.NotificationsNone, null, tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text("Budget alerts", style = MaterialTheme.typography.titleMedium)
                    Text("A notification when a budget reaches 80% or 100%.", style = MaterialTheme.typography.bodySmall)
                }
                TextButton(onClick = { notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }) { Text("Allow") }
            }
        }
    }
    Spacer(Modifier.height(16.dp))
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
        Column(Modifier.padding(16.dp)) {
            Text("Your data lives only here", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Text("Because nothing is stored online, uninstalling the app or using \"Wipe all data\" deletes it for good. " +
                "To move phones, make an encrypted backup file in Privacy → Backup.", style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
fun LockScreen(onUnlock: () -> Unit) {
    LaunchedEffect(Unit) { onUnlock() }
    Surface(Modifier.fillMaxSize(), color = Brand.Teal) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            LensMark(96.dp, background = null)
            Spacer(Modifier.height(16.dp))
            Text("Paisa Lens is locked", color = Brand.Paper, style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.height(20.dp))
            Button(onClick = onUnlock, colors = ButtonDefaults.buttonColors(containerColor = Brand.Mint, contentColor = Brand.TealDark)) {
                Icon(Icons.Default.Fingerprint, null); Spacer(Modifier.width(8.dp)); Text("Unlock")
            }
        }
    }
}
