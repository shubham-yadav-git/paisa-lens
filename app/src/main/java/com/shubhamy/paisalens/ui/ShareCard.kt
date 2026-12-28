package com.shubhamy.paisalens.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import androidx.core.content.ContextCompat
import com.shubhamy.paisalens.R
import com.shubhamy.paisalens.core.ShareContent

/**
 * Draws [ShareContent] as a picture: always light, always the same width, whatever the phone's theme or
 * font size. It is drawn from scratch, not captured, so screenshots can stay blocked.
 */
object ShareCard {
    const val WIDTH = 1080
    private const val PAD = 72
    private const val INNER = WIDTH - 2 * PAD
    private const val TEAL = 0xFF0F5E5C.toInt()
    private const val INK = 0xFF1C2321.toInt()
    private const val MUTED = 0xFF4A524F.toInt()
    private const val PAPER = 0xFFFAF8F3.toInt()

    private fun paint(size: Float, color: Int, bold: Boolean = false) = TextPaint(TextPaint.ANTI_ALIAS_FLAG).apply {
        textSize = size; this.color = color; typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
    }

    private fun layout(text: String, p: TextPaint, width: Int = INNER, lines: Int = 8, end: Boolean = false) =
        StaticLayout.Builder.obtain(text, 0, text.length, p, width).setMaxLines(lines).setEllipsize(TextUtils.TruncateAt.END)
            .setAlignment(if (end) Layout.Alignment.ALIGN_OPPOSITE else Layout.Alignment.ALIGN_NORMAL).build()

    fun render(ctx: Context, c: ShareContent): Bitmap {
        // Laid out first, so the picture is exactly as tall as its content.
        val draws = mutableListOf<(Canvas) -> Unit>()
        var y = PAD
        fun put(l: StaticLayout, x: Int = PAD, gap: Int = 0, advance: Boolean = true) {
            val top = y
            draws += { it.save(); it.translate(x.toFloat(), top.toFloat()); l.draw(it); it.restore() }
            if (advance) y += l.height + gap
        }
        val logo = ContextCompat.getDrawable(ctx, R.mipmap.ic_launcher)
        logo?.setBounds(PAD, y, PAD + 72, y + 72)
        draws += { logo?.draw(it) }
        y += 12
        put(layout("Paisa Lens", paint(38f, TEAL, bold = true), INNER - 96), x = PAD + 96, gap = 48)

        put(layout(c.title, paint(44f, INK, bold = true)), gap = 8)
        put(layout(c.amount, paint(92f, TEAL, bold = true), lines = 2), gap = 16)
        c.details.forEach { put(layout(it, paint(36f, MUTED)), gap = 8) }

        for (s in c.sections) {
            y += 32
            s.title?.let { put(layout(it, paint(36f, TEAL, bold = true)), gap = 16) }
            for (r in s.rows) {
                val amount = layout(r.amount, paint(38f, INK, bold = true), 380, 1, end = true)
                put(amount, x = WIDTH - PAD - 380, advance = false)
                val name = layout(r.name, paint(38f, INK), INNER - 404, 2)
                put(name, gap = if (r.detail == null) 18 else 0)
                r.detail?.let { put(layout(it, paint(30f, MUTED), INNER - 404), gap = 18) }
            }
            if (s.more > 0) put(layout(ShareContent.moreText(s.more), paint(34f, MUTED)))
        }
        y += 40
        put(layout(ShareContent.FOOTER, paint(30f, MUTED)))

        return Bitmap.createBitmap(WIDTH, y + PAD, Bitmap.Config.ARGB_8888).also { b ->
            val canvas = Canvas(b)
            canvas.drawColor(PAPER)
            draws.forEach { it(canvas) }
        }
    }
}
