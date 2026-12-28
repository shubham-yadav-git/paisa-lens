package com.shubhamy.paisalens.ingest

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.shubhamy.paisalens.MainActivity
import com.shubhamy.paisalens.R
import com.shubhamy.paisalens.app
import com.shubhamy.paisalens.core.Amounts
import com.shubhamy.paisalens.core.Category
import com.shubhamy.paisalens.core.Insights
import java.time.YearMonth

/** Budget alerts, computed and shown entirely on the device. */
object Alerts {
    private const val CHANNEL = "budgets"

    fun canNotify(context: Context) = Build.VERSION.SDK_INT < 33 ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    fun createChannel(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Budget alerts", NotificationManager.IMPORTANCE_DEFAULT).apply {
            description = "When a monthly budget reaches 80% or 100%"
        })
    }

    suspend fun checkBudgets(context: Context) {
        val app = context.app
        val budgets = app.repo.dao.budgets()
        if (budgets.isEmpty()) return
        val month = YearMonth.now()
        val book = app.repo.loadBook()
        val summary = Insights().summary(app.repo.dao.all().map { it.toView(book) }, month)
        val alerted = app.prefs.budgetAlerted.split(",").filter { it.startsWith("$month|") }.toMutableSet()
        for (b in budgets) {
            val cat = if (b.key == "ALL") null else runCatching { Category.valueOf(b.key) }.getOrNull()
            val spent = if (cat == null) summary.netSpentPaise else summary.byCategory.firstOrNull { it.first == cat }?.second ?: 0
            val pct = spent * 100 / b.monthlyPaise
            val level = when { pct >= 100 -> 100; pct >= 80 -> 80; else -> continue }
            val tag = "$month|${b.key}|$level"
            if (tag in alerted) continue
            alerted += tag
            val label = cat?.label ?: "Overall"
            notify(context, b.key.hashCode() + level,
                if (level == 100) "$label budget used up" else "$label budget at $pct%",
                "${Amounts.format(spent)} of ${Amounts.format(b.monthlyPaise)} this month")
        }
        app.prefs.budgetAlerted = alerted.joinToString(",")
    }

    private fun notify(context: Context, id: Int, title: String, text: String) = notify(context, CHANNEL, id, title, text)

    @SuppressLint("MissingPermission")  // canNotify checks it; lint can't see through the call
    fun notify(context: Context, channel: String, id: Int, title: String, text: String) {
        if (!canNotify(context)) return
        val pi = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_stat_lens)
            .setContentTitle(title).setContentText(text)
            .setContentIntent(pi).setAutoCancel(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .build()
        NotificationManagerCompat.from(context).notify(id, n)
    }
}
