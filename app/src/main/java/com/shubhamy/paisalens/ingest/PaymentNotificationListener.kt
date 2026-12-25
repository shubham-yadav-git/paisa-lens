package com.shubhamy.paisalens.ingest

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.shubhamy.paisalens.app
import com.shubhamy.paisalens.core.EmailParser
import com.shubhamy.paisalens.core.NotificationParser
import kotlinx.coroutines.launch

/**
 * Reads payment confirmations from the UPI apps in [NotificationParser.APPS], and (when the
 * user leaves it on) bank alerts and order confirmations from the email apps in [EMAIL_APPS].
 * Notifications from every other app, and every email that isn't a transaction, are ignored
 * immediately and never stored.
 */
class PaymentNotificationListener : NotificationListenerService() {
    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (sbn.packageName in EMAIL_APPS) { onEmail(sbn); return }
        if (sbn.packageName !in NotificationParser.APPS) return
        val extras = sbn.notification?.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
        val text = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: extras.getCharSequence(Notification.EXTRA_TEXT))?.toString()
        val record = NotificationParser.parse(sbn.packageName, title, text, sbn.postTime, sbn.key) ?: return
        val ctx = applicationContext
        SmsReceiver.scope.launch {
            ctx.app.repo.ingest(record)
            Alerts.checkBudgets(ctx)
        }
    }

    private fun onEmail(sbn: StatusBarNotification) {
        val ctx = applicationContext
        if (!ctx.app.prefs.emailNotifications) return
        val n = sbn.notification ?: return
        // Group summaries ("3 new emails") carry no single email.
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        val extras = n.extras ?: return
        val sender = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
        val subject = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
        val body = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: subject)?.toString() ?: return
        // Parsed in memory; anything that isn't a bank alert or an order is dropped here.
        val record = EmailParser.parse(sender, subject, body, sbn.postTime) ?: return
        SmsReceiver.scope.launch {
            ctx.app.repo.ingest(record)
            Alerts.checkBudgets(ctx)
        }
    }

    companion object {
        /** Email apps whose notifications may carry bank alerts and order confirmations. */
        val EMAIL_APPS = setOf(
            "com.google.android.gm",                 // Gmail
            "com.microsoft.office.outlook",          // Outlook
            "com.yahoo.mobile.client.android.mail",  // Yahoo Mail
            "com.samsung.android.email.provider",    // Samsung Email
            "ch.protonmail.android",                 // Proton Mail
            "me.bluemail.mail",                      // BlueMail
            "com.zoho.mail",                         // Zoho Mail
        )

        fun isEnabled(context: Context): Boolean {
            val flat = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners") ?: return false
            val me = ComponentName(context, PaymentNotificationListener::class.java)
            return flat.split(":").any { ComponentName.unflattenFromString(it) == me }
        }
    }
}
