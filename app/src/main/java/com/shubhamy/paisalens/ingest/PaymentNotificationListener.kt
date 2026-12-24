package com.shubhamy.paisalens.ingest

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.shubhamy.paisalens.app
import com.shubhamy.paisalens.core.NotificationParser
import kotlinx.coroutines.launch

/**
 * Reads payment confirmations from the UPI apps in [NotificationParser.APPS] only.
 * Notifications from every other app are ignored immediately and never stored.
 */
class PaymentNotificationListener : NotificationListenerService() {
    override fun onNotificationPosted(sbn: StatusBarNotification) {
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

    companion object {
        fun isEnabled(context: Context): Boolean {
            val flat = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners") ?: return false
            val me = ComponentName(context, PaymentNotificationListener::class.java)
            return flat.split(":").any { ComponentName.unflattenFromString(it) == me }
        }
    }
}
