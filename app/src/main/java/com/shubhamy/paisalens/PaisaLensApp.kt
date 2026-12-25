package com.shubhamy.paisalens

import android.app.Application
import android.content.Context
import com.shubhamy.paisalens.data.AppDatabase
import com.shubhamy.paisalens.data.Repository
import com.shubhamy.paisalens.ingest.Alerts

class PaisaLensApp : Application() {
    @Volatile private var dbInstance: AppDatabase? = null
    @Volatile private var repoInstance: Repository? = null
    val db: AppDatabase get() = dbInstance ?: synchronized(this) { dbInstance ?: AppDatabase.open(this).also { dbInstance = it } }
    val repo: Repository get() = repoInstance ?: synchronized(this) { repoInstance ?: Repository(db).also { repoInstance = it } }
    val prefs: Prefs by lazy { Prefs(this) }

    override fun onCreate() {
        super.onCreate()
        Alerts.createChannel(this)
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
    fun clear() = p.edit().clear().commit()
}
