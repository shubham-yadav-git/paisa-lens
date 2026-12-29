package com.shubhamy.paisalens

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.compose.runtime.*
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.fragment.app.FragmentActivity
import com.shubhamy.paisalens.ui.*

class MainActivity : FragmentActivity() {
    private val vm: AppViewModel by viewModels()
    private var locked by mutableStateOf(false)
    private var pendingShare by mutableStateOf<Intent?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Money screens are kept out of screenshots and the recent-apps preview (release builds).
        if (BuildConfig.SECURE_SCREENS) window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        // Opened afresh: ask. Recreated (rotation, theme, font size): as it was.
        if (savedInstanceState == null) app.unlocked = false
        locked = app.prefs.lockEnabled && !app.unlocked && !app.demoMode
        pendingShare = intent?.takeIf { it.action == Intent.ACTION_SEND }

        setContent {
            PaisaTheme {
                var onboarded by remember { mutableStateOf(app.prefs.onboarded || app.demoMode) }
                when {
                    !onboarded -> OnboardingScreen(vm, onRequestLock = ::changeLock) { app.prefs.onboarded = true; onboarded = true }
                    locked -> LockScreen(onUnlock = { authenticate { app.unlocked = true; locked = false } })
                    else -> {
                        val share = pendingShare
                        LaunchedEffect(share) { if (share != null) { handleShare(share); pendingShare = null } }
                        AppScaffold(vm, onRequestLock = ::changeLock, onWiped = ::restart, initialOverlays = demoOverlays(),
                            initialTab = if (BuildConfig.DEBUG && app.demoMode && intent?.getStringExtra("PLOpen") == "privacy") Tab.PRIVACY else Tab.HOME)
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == Intent.ACTION_SEND) pendingShare = intent
    }

    override fun onStop() {
        super.onStop()
        app.backgroundedAt = SystemClock.elapsedRealtime()
    }

    override fun onStart() {
        super.onStart()
        // Re-lock after a minute in the background.
        if (app.prefs.lockEnabled && !app.demoMode && app.backgroundedAt > 0 && SystemClock.elapsedRealtime() - app.backgroundedAt > 60_000) {
            app.unlocked = false
            locked = true
        }
    }

    /**
     * Debug screenshots: `-e PLOpen balances|cards|upcoming|card:4002|accounts|account:1234|drill:<key>|reconcile:<last4>|unparsed|privacy|review|why:merged|why:transfer|why:bill|dup:found|dup:none`
     * (drill keys in demoDrill) on the demo launch.
     */
    private fun demoOverlays(): List<Overlay> {
        if (!BuildConfig.DEBUG || !app.demoMode) return emptyList()
        // `-e PLImport file:///…` imports a statement into the demo database (the account picker shows).
        intent?.getStringExtra("PLImport")?.let { vm.importStatement(Uri.parse(it), null) }
        val open = intent?.getStringExtra("PLOpen") ?: return emptyList()
        return when {
            open == "balances" -> listOf(Overlay.Balances)
            open == "cards" -> listOf(Overlay.Cards)
            open == "upcoming" -> listOf(Overlay.Upcoming)
            open.startsWith("card:") -> listOf(Overlay.Cards, Overlay.Card(open.removePrefix("card:")))
            open.startsWith("drill:") -> listOf(Overlay.DemoDrill(open))
            open == "accounts" -> listOf(Overlay.Accounts)
            open.startsWith("account:") -> listOf(Overlay.Accounts, Overlay.AccountEdit("acct:" + open.removePrefix("account:")))
            open.startsWith("reconcile:") -> listOf(Overlay.Accounts, Overlay.DemoReconcile(open.removePrefix("reconcile:")))
            open == "unparsed" -> listOf(Overlay.Unparsed)
            open == "review" -> listOf(Overlay.Review)
            open.startsWith("why:") || open.startsWith("dup:") -> listOf(Overlay.DemoExplain(open))
            else -> emptyList()
        }
    }

    private fun handleShare(i: Intent) {
        @Suppress("DEPRECATION")
        val stream = i.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
        val text = i.getStringExtra(Intent.EXTRA_TEXT)
        when {
            stream != null -> vm.importStatement(stream, null)
            !text.isNullOrBlank() -> vm.importOrderText(text)
        }
    }

    fun canAuthenticate(): Boolean =
        BiometricManager.from(this).canAuthenticate(BIOMETRIC_WEAK or DEVICE_CREDENTIAL) == BiometricManager.BIOMETRIC_SUCCESS

    /** Turning App lock on or off. Without a screen lock on the phone it would protect nothing, so it stays off. */
    private fun changeLock(onSuccess: () -> Unit) {
        if (!canAuthenticate() && !app.prefs.lockEnabled) {
            Toast.makeText(this, "Set a screen lock in your phone's settings first", Toast.LENGTH_LONG).show()
            return
        }
        authenticate { app.unlocked = true; onSuccess() }
    }

    private fun authenticate(onSuccess: () -> Unit) {
        if (!canAuthenticate()) { onSuccess(); return }
        val prompt = BiometricPrompt(this, ContextCompat.getMainExecutor(this), object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) = onSuccess()
        })
        prompt.authenticate(
            BiometricPrompt.PromptInfo.Builder()
                .setTitle("Unlock Paisa Lens")
                .setSubtitle("Your data stays on this phone")
                .setAllowedAuthenticators(BIOMETRIC_WEAK or DEVICE_CREDENTIAL)
                .build()
        )
    }

    private fun restart() {
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        finishAffinity()
        Runtime.getRuntime().exit(0)
    }
}
