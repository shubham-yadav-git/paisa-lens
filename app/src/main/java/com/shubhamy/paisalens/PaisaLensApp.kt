package com.shubhamy.paisalens

import android.app.Application
import android.content.Context
import com.shubhamy.paisalens.core.MerchantAliases
import com.shubhamy.paisalens.data.AppDatabase
import com.shubhamy.paisalens.data.Repository
import com.shubhamy.paisalens.ingest.Alerts
import com.shubhamy.paisalens.ingest.Reminders
import kotlinx.coroutines.flow.MutableStateFlow

class PaisaLensApp : Application() {
    @Volatile private var dbInstance: AppDatabase? = null
    @Volatile private var repoInstance: Repository? = null
    val db: AppDatabase get() = dbInstance ?: synchronized(this) { dbInstance ?: AppDatabase.open(this).also { dbInstance = it } }
    val repo: Repository get() = repoInstance ?: synchronized(this) { repoInstance ?: Repository(db).also { wire(it); repoInstance = it } }
    val prefs: Prefs by lazy { Prefs(this) }
    /** The phone's built-in model (Gemini Nano via AICore); debug demo builds may swap in a stand-in. */
    @Volatile var aiReader: com.shubhamy.paisalens.core.MessageReader = com.shubhamy.paisalens.ingest.GeminiNanoReader()

    /**
     * Reconciliation marks a later change cleared ("accountKey|throughDay"), for the small note on the
     * account. Kept in prefs (not in demo mode) so a change made while the app was closed still shows.
     */
    val clearedMarks: MutableStateFlow<Set<String>> by lazy { MutableStateFlow(if (demoMode) emptySet() else prefs.clearedMarks) }

    private fun wire(r: Repository) {
        r.onMarksCleared = { gone -> updateClearedMarks { it + gone.map { m -> "${m.accountKey}|${m.throughDay}" } } }
    }

    /** Replaces the cleared-mark notes; [f] gets the current set. */
    fun updateClearedMarks(f: (Set<String>) -> Set<String>) {
        val next = f(clearedMarks.value)
        clearedMarks.value = next
        if (!demoMode) prefs.clearedMarks = next
    }

    /** DEBUG screenshots only: an in-memory database, nothing written to disk or prefs. */
    @Volatile var demoMode = false
        private set

    /**
     * App lock, kept for the life of the process: a rotated or restored screen asks here, and a
     * process Android killed and brought back starts locked.
     */
    @Volatile var unlocked = false
    /** When the app last left the screen (elapsedRealtime), 0 before that. */
    @Volatile var backgroundedAt = 0L

    override fun onCreate() {
        super.onCreate()
        // The shared merchant alias table, before anything can ingest a message.
        MerchantAliases.shared = MerchantAliases.parse(assets.open(MerchantAliases.FILE_NAME).bufferedReader().use { it.readText() })
        Alerts.createChannel(this)
        Reminders.createChannel(this)
        kotlin.concurrent.thread { com.shubhamy.paisalens.ui.ShareFiles.clean(this) }
        // Every process start (app, SMS, notification listener after boot) re-arms the daily check.
        Reminders.arm(this)
    }

    /** Swaps in a throwaway database for demo data (debug builds call this before any screen opens). */
    @Synchronized fun useDemoDatabase(db: AppDatabase) {
        demoMode = true
        Reminders.arm(this)
        dbInstance = db
        repoInstance = Repository(db).also { wire(it) }
    }

    /** Closes the DB so "Wipe all data" can delete the file. */
    @Synchronized fun closeDb() { dbInstance?.close(); dbInstance = null; repoInstance = null }
}

val Context.app get() = applicationContext as PaisaLensApp

class Prefs(context: Context) {
    private val p = context.getSharedPreferences("paisalens_prefs", Context.MODE_PRIVATE)
    var onboarded: Boolean get() = p.getBoolean("onboarded", false); set(v) { p.edit().putBoolean("onboarded", v).apply() }
    var lockEnabled: Boolean get() = p.getBoolean("lock", false); set(v) { p.edit().putBoolean("lock", v).apply() }
    var smsEnabled: Boolean get() = p.getBoolean("sms", false); set(v) { p.edit().putBoolean("sms", v).apply() }
    var lastSmsScan: Long get() = p.getLong("lastSmsScan", 0); set(v) { p.edit().putLong("lastSmsScan", v).apply() }
    /** Read bank alerts and order emails from email-app notifications (needs notification access). */
    var emailNotifications: Boolean get() = p.getBoolean("emailNotifs", true); set(v) { p.edit().putBoolean("emailNotifs", v).apply() }
    var budgetAlerted: String get() = p.getString("budgetAlerted", "") ?: ""; set(v) { p.edit().putString("budgetAlerted", v).apply() }
    /** Past SMS were read once more for card statements after card tracking arrived. */
    var cardsBackfilled: Boolean get() = p.getBoolean("cardsBackfilled", false); set(v) { p.edit().putBoolean("cardsBackfilled", v).apply() }
    /** Card due dates and expected bills, the day(s) before. */
    var billReminders: Boolean get() = p.getBoolean("billReminders", true); set(v) { p.edit().putBoolean("billReminders", v).apply() }
    /** Reminder keys already shown (pruned to recent ones). */
    var remindersSent: Set<String> get() = p.getStringSet("remindersSent", emptySet()) ?: emptySet(); set(v) { p.edit().putStringSet("remindersSent", v).apply() }
    /** Epoch day of the last reminder check. */
    var reminderCheckDay: Long get() = p.getLong("reminderCheckDay", -1); set(v) { p.edit().putLong("reminderCheckDay", v).apply() }
    /** The [AccountRules.VERSION] existing data was last re-derived with; each new version runs the recompute once. */
    var accountRulesVersion: Int get() = p.getInt("accountRulesVersion", 0); set(v) { p.edit().putInt("accountRulesVersion", v).apply() }
    /** The [PayeeName.VERSION] saved notification rows without a name were last read again with. */
    var nameRulesVersion: Int get() = p.getInt("nameRulesVersion", 0); set(v) { p.edit().putInt("nameRulesVersion", v).apply() }
    /** Reconciliation marks cleared by a later change ("accountKey|throughDay"), see [PaisaLensApp.clearedMarks]. */
    var clearedMarks: Set<String> get() = p.getStringSet("clearedMarks", emptySet()) ?: emptySet(); set(v) { p.edit().putStringSet("clearedMarks", v).apply() }
    /** "On-device AI" switch (Privacy); on by default, used only when the OS says the model is available. */
    var aiEnabled: Boolean get() = p.getBoolean("aiEnabled", true); set(v) { p.edit().putBoolean("aiEnabled", v).apply() }
    /** "Why this?" on a transaction stays open or closed as last left. */
    var whyExpanded: Boolean get() = p.getBoolean("whyExpanded", false); set(v) { p.edit().putBoolean("whyExpanded", v).apply() }
    /** Version code of the update the user tapped "Later" on; a newer one shows again. */
    var updateDismissed: Int get() = p.getInt("updateDismissed", 0); set(v) { p.edit().putInt("updateDismissed", v).apply() }
    /** The [com.shubhamy.paisalens.core.SmsParser.VERSION] the inbox was last read from the start with. */
    var smsRulesVersion: Int get() = p.getInt("smsRulesVersion", 0); set(v) { p.edit().putInt("smsRulesVersion", v).apply() }
    /** The notice about banks no longer texting small payments was put away. */
    var smallSmsNoticeSeen: Boolean get() = p.getBoolean("smallSmsNoticeSeen", false); set(v) { p.edit().putBoolean("smallSmsNoticeSeen", v).apply() }
    fun clear() = p.edit().clear().commit()
}
