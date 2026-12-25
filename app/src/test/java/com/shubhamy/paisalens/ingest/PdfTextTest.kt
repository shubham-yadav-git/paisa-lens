package com.shubhamy.paisalens.ingest

import com.shubhamy.paisalens.core.Direction
import com.shubhamy.paisalens.core.PdfStatementParser
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.encryption.AccessPermission
import com.tom_roush.pdfbox.pdmodel.encryption.StandardProtectionPolicy
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.time.ZoneId

/** End to end on the JVM: a PDF written with PdfBox → PdfText → statement rows. Includes a password-protected PDF. */
class PdfTextTest {
    private val lines = listOf(
        "Statement of Account  A/c XXXX1234",
        "Date Narration Withdrawal Deposit Balance",
        "Opening Balance 11,000.00",
        "24/12/26 UPI-SWIGGY-swiggy@icici-436512345678 450.00 10,550.00",
        "25/12/26 NEFT CR-ACME PVT LTD-SALARY 85,000.00 95,550.00",
    )

    private fun makePdf(userPassword: String? = null): ByteArray {
        PDDocument().use { doc ->
            val page = PDPage(); doc.addPage(page)
            PDPageContentStream(doc, page).use { cs ->
                cs.beginText(); cs.setFont(PDType1Font.HELVETICA, 11f); cs.newLineAtOffset(36f, 750f)
                for (l in lines) { cs.showText(l); cs.newLineAtOffset(0f, -22f) }
                cs.endText()
            }
            if (userPassword != null) {
                doc.protect(StandardProtectionPolicy("owner-$userPassword", userPassword, AccessPermission()).apply { encryptionKeyLength = 128 })
            }
            return ByteArrayOutputStream().also { doc.save(it) }.toByteArray()
        }
    }

    @Test fun plainPdf() {
        val bytes = makePdf()
        assertTrue(PdfText.looksLikePdf(bytes))
        val r = PdfText.extract(bytes, null)
        assertTrue(r.toString(), r is PdfText.Result.Text)
        val rep = PdfStatementParser.parse("s.pdf", (r as PdfText.Result.Text).text, "1234", ZoneId.of("Asia/Kolkata"))
        assertEquals(r.text, 2, rep.records.size)
        assertEquals(45000L, rep.records.first().amountPaise)
        assertEquals(Direction.DEBIT, rep.records.first().direction)
        assertEquals(Direction.CREDIT, rep.records.last().direction)
    }

    @Test fun passwordProtectedPdf() {
        val bytes = makePdf(userPassword = "01011990")
        assertEquals(PdfText.Result.Locked, PdfText.extract(bytes, null))
        assertEquals(PdfText.Result.Locked, PdfText.extract(bytes, "wrong"))
        val r = PdfText.extract(bytes, "01011990")
        assertTrue(r.toString(), r is PdfText.Result.Text && r.text.contains("SWIGGY"))
    }

    @Test fun garbageIsFailedNotLocked() {
        assertEquals("open", (PdfText.extract("%PDF-1.4 nonsense".toByteArray(), null) as PdfText.Result.Failed).stage)
    }

    /** A table stored column by column (all dates, then narrations, then amounts), as many bank PDFs are. */
    @Test fun columnWiseTableKeepsRowsTogether() {
        val rows = listOf(
            listOf("Date", "Narration", "Withdrawal", "Deposit", "Balance"),
            listOf("", "Opening Balance", "", "", "11,000.00"),
            listOf("24/12/2026", "UPI-SWIGGY-436512345678", "450.00", "", "10,550.00"),
            listOf("25/12/2026", "NEFT CR-ACME PVT LTD-SALARY", "", "85,000.00", "95,550.00"),
            listOf("26/12/2026", "POS BIG BAZAAR", "1,550.00", "", "94,000.00"),
        )
        val xs = listOf(30f, 110f, 330f, 410f, 490f)
        val bytes = PDDocument().use { doc ->
            val page = PDPage(); doc.addPage(page)
            PDPageContentStream(doc, page).use { cs ->
                for (col in xs.indices) for ((r, row) in rows.withIndex()) {
                    if (row[col].isEmpty()) continue
                    cs.beginText(); cs.setFont(PDType1Font.HELVETICA, 9f)
                    cs.newLineAtOffset(xs[col], 740f - r * 18f); cs.showText(row[col]); cs.endText()
                }
            }
            ByteArrayOutputStream().also { doc.save(it) }.toByteArray()
        }
        val text = (PdfText.extract(bytes, null) as PdfText.Result.Text).text
        val rep = PdfStatementParser.parse("s.pdf", text, "1234", ZoneId.of("Asia/Kolkata"))
        assertEquals(text, listOf(450_00L, 85_000_00L, 1_550_00L), rep.records.map { it.amountPaise })
        assertEquals(text, listOf(Direction.DEBIT, Direction.CREDIT, Direction.DEBIT), rep.records.map { it.direction })
    }

    /** Every bank layout in testdata/pdf-statements.json, drawn column by column into a real PDF and read back. */
    @Test fun everyBankLayoutAsColumnWisePdf() {
        var dir: java.io.File? = java.io.File("").absoluteFile
        while (dir != null && !java.io.File(dir, "testdata/pdf-statements.json").exists()) dir = dir.parentFile
        val cases = org.json.JSONObject(java.io.File(dir!!, "testdata/pdf-statements.json").readText()).getJSONArray("cases")
        val zone = ZoneId.of("Asia/Kolkata")
        val failures = mutableListOf<String>()
        val font = PDType1Font.HELVETICA
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val rows = c.getString("text").split("\n").map { r -> r.split("  ").filter { it.isNotEmpty() } }
            val cols = rows.maxOf { it.size }
            val size = 5.5f
            val xs = mutableListOf(20f)
            for (k in 0 until cols) {
                val w = rows.mapNotNull { r -> r.getOrNull(k)?.let { font.getStringWidth(it) / 1000 * size } }.maxOrNull() ?: 10f
                xs += xs[k] + w + 8f
            }
            val bytes = PDDocument().use { doc ->
                val page = PDPage(com.tom_roush.pdfbox.pdmodel.common.PDRectangle(maxOf(612f, xs.last() + 20f), 792f)); doc.addPage(page)
                PDPageContentStream(doc, page).use { cs ->
                    for (k in 0 until cols) for ((r, row) in rows.withIndex()) {
                        val cell = row.getOrNull(k) ?: continue
                        cs.beginText(); cs.setFont(font, size); cs.newLineAtOffset(xs[k], 760f - r * 14f); cs.showText(cell); cs.endText()
                    }
                }
                ByteArrayOutputStream().also { doc.save(it) }.toByteArray()
            }
            val text = (PdfText.extract(bytes, null) as PdfText.Result.Text).text
            val rep = PdfStatementParser.parse("x.pdf", text, "1234", zone)
            val exp = c.getJSONArray("expected")
            val want = (0 until exp.length()).map { j -> exp.getJSONObject(j).let { "${it.getString("date")} ${it.getLong("amountPaise")} ${it.getString("direction")}" } }
            val got = rep.records.map { "${java.time.Instant.ofEpochMilli(it.timestamp).atZone(zone).toLocalDate()} ${it.amountPaise} ${it.direction}" }
            if (got != want) failures += "${c.getString("bank")}:\n  want $want\n  got  $got"
        }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }
}
