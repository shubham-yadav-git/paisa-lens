package com.shubhamy.paisalens.ingest

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import com.shubhamy.paisalens.app
import com.shubhamy.paisalens.core.CardAlerts
import com.shubhamy.paisalens.core.ParsedRecord
import com.shubhamy.paisalens.core.SmsParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Live bank alerts. Only business senders are parsed; personal SMS are dropped untouched. */
class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val app = context.app
        if (!app.prefs.smsEnabled) return
        val parts = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return
        val sender = parts.firstOrNull()?.originatingAddress ?: return
        if (!SmsParser.isBusinessSender(sender)) return
        val body = parts.joinToString("") { it.messageBody ?: "" }
        // Receive time, the same value the SMS app stores in the inbox's DATE column, so a later
        // inbox scan recognises this exact message (the PDU's carrier timestamp can be hours off).
        val ts = System.currentTimeMillis()
        val pending = goAsync()
        scope.launch {
            try { SmsScanner.handle(context, sender, body, ts); Alerts.checkBudgets(context) } finally { pending.finish() }
        }
    }
    companion object { val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO) }
}

object SmsScanner {
    data class Progress(val scanned: Int, val added: Int)

    suspend fun handle(context: Context, sender: String, body: String, ts: Long): Boolean {
        val repo = context.app.repo
        // Card statements and limits are read from every bank SMS, whatever SmsParser makes of it.
        CardAlerts.parse(sender, body, ts)?.let { repo.addCardEvent(it, sender, body) }
        return when (val r = SmsParser.parse(sender, body, ts)) {
            is SmsParser.Result.Parsed -> { repo.ingest(r.record); true }
            is SmsParser.Result.Unparsed -> { repo.addUnparsed(sender, ts, body); false }
            SmsParser.Result.Ignored -> false
        }
    }

    /**
     * Reads the SMS inbox since the last scan (first time: [days] back). Bodies of personal
     * messages are never read into memory: senders are filtered first.
     */
    suspend fun scanInbox(context: Context, days: Int = 180, onProgress: (Progress) -> Unit = {}): Progress {
        val prefs = context.app.prefs
        val windowStart = System.currentTimeMillis() - days * 86_400_000L
        val since = maxOf(prefs.lastSmsScan - 86_400_000L, windowStart)
        // New reading rules: once, also look further back for payments the old ones dropped. A text the app
        // already has, read or skipped, is left as it is, so nothing is added twice or offered again. Marked
        // as done first: if this ever fails, the next start must not try again.
        val rereading = prefs.smsRulesVersion < SmsParser.VERSION && since > windowStart
        prefs.smsRulesVersion = SmsParser.VERSION
        val known = if (rereading) context.app.repo.knownSmsTexts() else emptySet()
        // Card tracking came after the first scans: read the whole window once for card events only.
        val cardsSince = if (prefs.cardsBackfilled && !rereading) since else windowStart
        val repo = context.app.repo
        val parsed = mutableListOf<ParsedRecord>()
        var scanned = 0
        val cursor = context.contentResolver.query(
            Telephony.Sms.Inbox.CONTENT_URI,
            arrayOf(Telephony.Sms.ADDRESS, Telephony.Sms.DATE),
            "${Telephony.Sms.DATE} >= ?", arrayOf(cardsSince.toString()), "${Telephony.Sms.DATE} ASC",
        )
        val wanted = mutableListOf<Pair<String, Long>>()
        cursor?.use { c ->
            while (c.moveToNext()) {
                val addr = c.getString(0) ?: continue
                if (SmsParser.isBusinessSender(addr)) wanted += addr to c.getLong(1)
            }
        }
        // Second pass reads bodies only for business senders.
        val senders = wanted.map { it.first }.distinct()
        for (chunk in senders.chunked(50)) {
            val sel = "${Telephony.Sms.DATE} >= ? AND ${Telephony.Sms.ADDRESS} IN (${chunk.joinToString(",") { "?" }})"
            context.contentResolver.query(
                Telephony.Sms.Inbox.CONTENT_URI, arrayOf(Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE),
                sel, arrayOf(cardsSince.toString()) + chunk, "${Telephony.Sms.DATE} ASC",
            )?.use { c ->
                while (c.moveToNext()) {
                    val addr = c.getString(0) ?: continue
                    val body = c.getString(1) ?: continue
                    val ts = c.getLong(2)
                    CardAlerts.parse(addr, body, ts)?.let { repo.addCardEvent(it, addr, body) }
                    if (ts < since) { // older than the normal scan: card events, and what the new rules can now read
                        if (rereading && body !in known) (SmsParser.parse(addr, body, ts) as? SmsParser.Result.Parsed)?.let { parsed += it.record }
                        continue
                    }
                    scanned++
                    when (val r = SmsParser.parse(addr, body, ts)) {
                        is SmsParser.Result.Parsed -> parsed += r.record
                        is SmsParser.Result.Unparsed -> repo.addUnparsed(addr, ts, body)
                        SmsParser.Result.Ignored -> {}
                    }
                    if (scanned % 100 == 0) onProgress(Progress(scanned, parsed.size))
                }
            }
        }
        val res = repo.ingestAll(parsed)
        prefs.lastSmsScan = System.currentTimeMillis()
        prefs.cardsBackfilled = true
        prefs.smsRulesVersion = SmsParser.VERSION
        val added = (res[com.shubhamy.paisalens.data.Repository.Outcome.ADDED] ?: 0)
        return Progress(scanned, added).also(onProgress)
    }
}
