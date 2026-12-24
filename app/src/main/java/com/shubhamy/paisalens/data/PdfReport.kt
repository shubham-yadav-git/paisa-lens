package com.shubhamy.paisalens.data

import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import com.shubhamy.paisalens.core.*
import java.io.OutputStream
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Monthly report as a PDF, drawn on the device. */
object PdfReport {
    fun write(month: YearMonth, txns: List<TxnView>, out: OutputStream) {
        val ins = Insights()
        val s = ins.summary(txns, month)
        val doc = PdfDocument()
        val w = 595; val h = 842 // A4 at 72 dpi
        var page = doc.startPage(PdfDocument.PageInfo.Builder(w, h, 1).create())
        var c = page.canvas
        var y = 56f
        val teal = Color.rgb(15, 94, 92)
        val title = Paint().apply { color = teal; textSize = 22f; typeface = Typeface.DEFAULT_BOLD; isAntiAlias = true }
        val head = Paint().apply { color = Color.rgb(30, 30, 30); textSize = 14f; typeface = Typeface.DEFAULT_BOLD; isAntiAlias = true }
        val body = Paint().apply { color = Color.rgb(50, 50, 50); textSize = 11f; isAntiAlias = true }
        val muted = Paint().apply { color = Color.rgb(120, 120, 120); textSize = 9f; isAntiAlias = true }
        val bar = Paint().apply { color = Color.rgb(61, 220, 151) }
        var pageNo = 1
        fun newPageIfNeeded(need: Float) {
            if (y + need > h - 48) {
                doc.finishPage(page); pageNo++
                page = doc.startPage(PdfDocument.PageInfo.Builder(w, h, pageNo).create()); c = page.canvas; y = 56f
            }
        }
        c.drawText("Paisa Lens · ${month.format(DateTimeFormatter.ofPattern("MMMM yyyy", Locale.ENGLISH))}", 40f, y, title); y += 18
        c.drawText("Generated on your phone. Offline · No internet · No ads · No tracking", 40f, y, muted); y += 30
        c.drawText("Spent ${Amounts.format(s.netSpentPaise)}    Income ${Amounts.format(s.incomePaise)}    Refunds ${Amounts.format(s.refundsPaise)}", 40f, y, head); y += 30

        c.drawText("By category", 40f, y, head); y += 18
        val max = s.byCategory.maxOfOrNull { it.second } ?: 1
        for ((cat, amt) in s.byCategory) {
            newPageIfNeeded(18f)
            c.drawText(cat.label, 40f, y, body)
            c.drawRect(190f, y - 9, 190f + 260f * amt / max, y + 1, bar)
            c.drawText(Amounts.format(amt), 460f, y, body); y += 18
        }
        y += 14
        newPageIfNeeded(40f)
        c.drawText("Top merchants", 40f, y, head); y += 18
        for ((m, amt) in s.topMerchants) { newPageIfNeeded(16f); c.drawText(m.take(40), 40f, y, body); c.drawText(Amounts.format(amt), 460f, y, body); y += 16 }
        y += 14
        val insights = ins.insights(txns, month)
        if (insights.isNotEmpty()) {
            newPageIfNeeded(40f); c.drawText("Observations", 40f, y, head); y += 18
            for (i in insights) { newPageIfNeeded(30f); c.drawText("• ${i.title}", 40f, y, body); y += 14; c.drawText(i.detail.take(95), 52f, y, muted); y += 16 }
        }
        y += 14
        newPageIfNeeded(40f); c.drawText("Transactions", 40f, y, head); y += 18
        val df = DateTimeFormatter.ofPattern("dd MMM", Locale.ENGLISH)
        for (t in txns.filter { ins.monthOf(it.timestamp) == month && it.counts }.sortedBy { it.timestamp }) {
            newPageIfNeeded(14f)
            val d = java.time.Instant.ofEpochMilli(t.timestamp).atZone(java.time.ZoneId.systemDefault()).format(df)
            c.drawText(d, 40f, y, body); c.drawText(t.merchant.take(34), 100f, y, body); c.drawText(t.category.label, 310f, y, muted)
            c.drawText((if (t.direction == Direction.CREDIT) "+" else "−") + Amounts.format(t.amountPaise), 460f, y, body); y += 14
        }
        doc.finishPage(page)
        doc.writeTo(out)
        doc.close()
    }
}
