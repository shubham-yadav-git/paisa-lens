package com.shubhamy.paisalens.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.google.android.play.core.appupdate.AppUpdateInfo
import com.google.android.play.core.appupdate.AppUpdateManagerFactory
import com.google.android.play.core.appupdate.AppUpdateOptions
import com.google.android.play.core.install.model.AppUpdateType
import com.google.android.play.core.install.model.UpdateAvailability
import com.shubhamy.paisalens.BuildConfig
import com.shubhamy.paisalens.app

/**
 * New versions, by way of the Play Store app: it does the checking and downloading, so Paisa Lens
 * keeps having no network access. Copies not installed from Play get [State.Unknown].
 */
object Updates {
    sealed interface State {
        data object Idle : State
        data object Checking : State
        data object UpToDate : State
        data class Available(val versionCode: Int) : State
        /** Play couldn't say: offline, no Play Store, or not installed from it. */
        data object Unknown : State
    }

    var state by mutableStateOf<State>(State.Idle)
        private set

    fun check(context: Context) {
        if (state == State.Checking) return
        state = State.Checking
        fetch(context) { info -> state = stateOf(info?.updateAvailability(), info?.availableVersionCode() ?: 0) }
    }

    /** Play's own full-screen update, which restarts the app when done; its store page if that can't start. */
    fun start(context: Context) = fetch(context) { info ->
        val activity = context.activity()
        val started = info != null && activity != null && info.isUpdateTypeAllowed(AppUpdateType.IMMEDIATE) && runCatching {
            AppUpdateManagerFactory.create(context.applicationContext)
                .startUpdateFlow(info, activity, AppUpdateOptions.defaultOptions(AppUpdateType.IMMEDIATE))
        }.isSuccess
        if (!started) openStore(context)
    }

    fun openStore(context: Context) {
        val id = "com.shubhamy.paisalens"
        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$id"))) }
            .onFailure { context.openUrl("https://play.google.com/store/apps/details?id=$id") }
    }

    /** An update already under way counts as available, so it can be picked up again. */
    internal fun stateOf(availability: Int?, versionCode: Int): State = when (availability) {
        UpdateAvailability.UPDATE_AVAILABLE, UpdateAvailability.DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS -> State.Available(versionCode)
        UpdateAvailability.UPDATE_NOT_AVAILABLE -> State.UpToDate
        else -> State.Unknown
    }

    private fun fetch(context: Context, done: (AppUpdateInfo?) -> Unit) {
        runCatching {
            AppUpdateManagerFactory.create(context.applicationContext).appUpdateInfo
                .addOnCompleteListener { done(if (it.isSuccessful) it.result else null) }
        }.onFailure { done(null) }
    }

    private tailrec fun Context.activity(): Activity? = when (this) {
        is Activity -> this
        is ContextWrapper -> baseContext.activity()
        else -> null
    }
}

/** Near the top of Privacy. */
@Composable
fun UpdateRow() {
    val ctx = LocalContext.current
    val s = Updates.state
    ListItem(
        headlineContent = { Text("Paisa Lens ${BuildConfig.VERSION_NAME}") },
        supportingContent = {
            Text(when (s) {
                Updates.State.Idle -> "The Play Store app does the checking; Paisa Lens stays offline"
                Updates.State.Checking -> "Checking…"
                Updates.State.UpToDate -> "You have the latest version"
                is Updates.State.Available -> "A new version is ready"
                Updates.State.Unknown -> "Couldn't check. Look on the Play Store instead."
            })
        },
        leadingContent = { Icon(Icons.Default.SystemUpdate, null) },
        trailingContent = {
            when (s) {
                is Updates.State.Available -> Button(onClick = { Updates.start(ctx) }) { Text("Update") }
                Updates.State.Unknown -> OutlinedButton(onClick = { Updates.openStore(ctx) }) { Text("Play Store") }
                Updates.State.Checking -> CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                else -> OutlinedButton(onClick = { Updates.check(ctx) }) { Text("Check for updates") }
            }
        },
    )
}

/** Home: looks once per app start, and shows only when there is a version the user hasn't put off. */
@Composable
fun UpdateCard() {
    val ctx = LocalContext.current
    val prefs = ctx.app.prefs
    var dismissed by remember { mutableIntStateOf(prefs.updateDismissed) }
    LaunchedEffect(Unit) { if (Updates.state == Updates.State.Idle && !ctx.app.demoMode) Updates.check(ctx) }
    val s = Updates.state as? Updates.State.Available ?: return
    if (s.versionCode <= dismissed) return
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Text("Update available", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Text("A new version of Paisa Lens is on the Play Store.", style = MaterialTheme.typography.bodySmall)
            Row(Modifier.padding(top = 8.dp)) {
                Button(onClick = { Updates.start(ctx) }) { Text("Update") }
                Spacer(Modifier.width(8.dp))
                TextButton(onClick = { prefs.updateDismissed = s.versionCode; dismissed = s.versionCode }) { Text("Later") }
            }
        }
    }
}
