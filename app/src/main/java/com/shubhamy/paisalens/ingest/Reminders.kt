package com.shubhamy.paisalens.ingest

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.shubhamy.paisalens.app
import com.shubhamy.paisalens.core.BillReminders
import com.shubhamy.paisalens.core.AccountRules
import com.shubhamy.paisalens.core.MoneySnapshot
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * Bill reminders: one alarm a day at about 10:00 (AlarmManager, no network, no
 * WorkManager). Re-armed when the app process starts (app, SMS receiver, notification
 * listener), after a reboot and after an update. What to show is decided by [BillReminders].
 */
object Reminders {
    const val CHANNEL = "bill_reminders"
    private const val HOUR = 10
    private const val REQUEST = 4201

    fun createChannel(context: Context) {
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Bill reminders", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Credit-card due dates and expected bills, a day or three before"
            })
    }

    private fun pending(context: Context, create: Boolean): PendingIntent? =
        PendingIntent.getBroadcast(context, REQUEST, Intent(context, ReminderReceiver::class.java),
            PendingIntent.FLAG_IMMUTABLE or (if (create) PendingIntent.FLAG_UPDATE_CURRENT else PendingIntent.FLAG_NO_CREATE))

    /** Schedules (or, with the toggle off, cancels) the daily check. Safe to call often. */
    fun arm(context: Context) {
        val app = context.app
        val am = context.getSystemService(AlarmManager::class.java)
        if (!app.prefs.billReminders || app.demoMode) {
            pending(context, false)?.let { am.cancel(it); it.cancel() }
            return
        }
        val zone = ZoneId.systemDefault()
        val now = ZonedDateTime.now(zone)
        val todayAt = now.toLocalDate().atTime(LocalTime.of(HOUR, 0)).atZone(zone)
        // Missed today's check (phone was off at 10:00)? Run it shortly; otherwise next 10:00.
        val first = when {
            now.isBefore(todayAt) -> todayAt
            app.prefs.reminderCheckDay < now.toLocalDate().toEpochDay() -> now.plusMinutes(1)
            else -> todayAt.plusDays(1)
        }
        // One alarm at a time, inside a 30-minute window (an inexact daily repeat may drift by many hours);
        // each run schedules the next. No exact-alarm permission needed.
        am.setWindow(AlarmManager.RTC_WAKEUP, first.toInstant().toEpochMilli(), 30 * 60_000L, pending(context, true)!!)
    }

    suspend fun check(context: Context) {
        val app = context.app
        if (!app.prefs.billReminders || app.demoMode) return
        val today = LocalDate.now()
        // Marked first: a failure below must not make arm() retry every minute.
        app.prefs.reminderCheckDay = today.toEpochDay()
        // Without permission nothing can show; keep the keys unsent so they show once it's granted.
        if (!Alerts.canNotify(context)) return
        val dao = app.repo.dao
        val book = app.repo.loadBook()
        val snap = MoneySnapshot.of(dao.all().map { it.toView(book) }, dao.cardEvents().map { it.toEvent() },
            dao.balanceRows().map { it.toObservation() }, System.currentTimeMillis(), dismissals = dao.dismissals().mapNotNull { it.toDismissal() }, book = book,
            paysCard = AccountRules.cardPayments(dao.cardBillRaws().map { it.toRow() }, book))
        val sent = app.prefs.remindersSent
        // Skipped, not-a-bill and hidden-card items get no reminder.
        val fresh = BillReminders.due(snap.cards, snap.upcoming, today, snap.dismissed).filter { it.key !in sent }
        fresh.forEach { Alerts.notify(context, CHANNEL, "remind|${it.key}".hashCode(), it.title, it.text) }
        // Keep keys whose date is recent so the set stays small.
        val keep = (sent + fresh.map { it.key }).filter { k ->
            Regex("""\d{4}-\d{2}-\d{2}""").find(k)?.value?.let { runCatching { LocalDate.parse(it) >= today.minusDays(10) }.getOrDefault(false) } ?: false
        }.toSet()
        app.prefs.remindersSent = keep
    }
}

/** Daily alarm, plus re-arming after reboot / app update. Not exported except for system broadcasts. */
class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> { Reminders.arm(context); return }
        }
        val pending = goAsync()
        SmsReceiver.scope.launch {
            try { Reminders.check(context) } finally { Reminders.arm(context); pending.finish() }
        }
    }
}
