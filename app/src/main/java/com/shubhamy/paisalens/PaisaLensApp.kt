package com.shubhamy.paisalens

import android.app.Application
import android.content.Context
import com.shubhamy.paisalens.data.AppDatabase
import com.shubhamy.paisalens.data.Repository
import com.shubhamy.paisalens.ingest.Alerts
import com.shubhamy.paisalens.ingest.Reminders

class PaisaLensApp : Application() {
    @Volatile private var dbInstance: AppDatabase? = null
    @Volatile private var repoInstance: Repository? = null
    val db: AppDatabase get() = dbInstance ?: synchronized(this) { dbInstance ?: AppDatabase.open(this).also { dbInstance = it } }
    val repo: Repository get() = repoInstance ?: synchronized(this) { repoInstance ?: Repository(db).also { repoInstance = it } }
    val prefs: Prefs by lazy { Prefs(this) }

    /** DEBUG screenshots only: an in-memory database, nothing written to disk or prefs. */
    @Volatile var demoMode = false
        private set

    override fun onCreate() {
        super.onCreate()
        Alerts.createChannel(this)
        Reminders.createChannel(this)
        // Every process start (app, SMS, notification listener after boot) re-arms the daily check.
        Reminders.arm(this)
    }

    /** Swaps in a throwaway database for demo data (debug builds call this before any screen opens). */
    @Synchronized fun useDemoDatabase(db: AppDatabase) {
        demoMode = true
        Reminders.arm(this)
        dbInstance = db
        repoInstance = Repository(db)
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
    /** Existing data was re-derived once with the account rules (after the v4 upgrade). */
    var accountsRecomputed: Boolean get() = p.getBoolean("accountsRecomputed", false); set(v) { p.edit().putBoolean("accountsRecomputed", v).apply() }
    fun clear() = p.edit().clear().commit()
}
