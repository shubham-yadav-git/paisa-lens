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
        assertEquals(PdfText.Result.Failed, PdfText.extract("%PDF-1.4 nonsense".toByteArray(), null))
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
}
