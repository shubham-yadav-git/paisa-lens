package com.shubhamy.paisalens.core

import org.junit.Assert.*
import org.junit.Test
import java.time.ZoneId

/** Opening / closing balance and skipped rows read at import time, for reconciliation. */
class StatementMetaTest {
    private val zone = ZoneId.of("Asia/Kolkata")

    @Test fun csvOldestFirstOpeningFromFirstRunningBalance() {
        val csv = "Date,Narration,Withdrawal,Deposit,Closing Balance\n" +
            "01/11/2026,UPI-ZEPTO-436512345000,99.00,,9901.00\n" +
            "02/11/2026,NEFT CR ACME,,5000.00,14901.00\n" +
            "03/11/2026,???,,,\n" +
            "*** End of statement ***\n"
        val r = StatementImporter.import("nov.csv", csv, "1234", zone)
        assertEquals(2, r.records.size)
        assertEquals(10_000_00L, r.openingPaise)
        assertEquals(14_901_00L, r.closingPaise)
        assertEquals(2, r.skippedRows)
        assertEquals(listOf("03/11/2026,???,,,", "*** End of statement ***"), r.skippedLines)
        assertFalse(r.upiApp)
    }

    @Test fun csvNewestFirst() {
        val csv = "Date,Narration,Withdrawal,Deposit,Balance\n" +
            "02/11/2026,NEFT CR ACME,,5000.00,14901.00\n" +
            "01/11/2026,UPI-ZEPTO-436512345000,99.00,,9901.00\n"
        val r = StatementImporter.import("nov.csv", csv, "1234", zone)
        assertEquals(10_000_00L, r.openingPaise)
        assertEquals(14_901_00L, r.closingPaise)
    }

    @Test fun csvWithoutBalancesHasNone() {
        val r = StatementImporter.import("a.csv", "Date,Narration,Withdrawal,Deposit\n01/11/2026,ZEPTO,99.00,\n", "1234", zone)
        assertNull(r.openingPaise); assertNull(r.closingPaise)
    }

    @Test fun pdfPrintedOpeningAndClosing() {
        val text = """
            Statement of account XX1234
            Opening Balance 10,000.00
            01/11/2026 UPI-ZEPTO-436512345000 99.00 9,901.00
            02/11/2026 NEFT CR ACME 5,000.00 14,901.00
            03/11/2026 CHARGES
            Closing Balance 14,901.00
        """.trimIndent()
        val r = PdfStatementParser.parse("nov.pdf", text, "1234", zone)
        assertEquals(2, r.records.size)
        assertEquals(10_000_00L, r.openingPaise)
        assertEquals(14_901_00L, r.closingPaise)
        assertEquals(1, r.skippedRows)
        assertEquals("2026-11-3 CHARGES", r.skippedLines.single())
    }

    @Test fun phonePeIsAUpiAppStatement() {
        val text = "Dec 24, 2026\n10:15 am\nPaid to SWIGGY\nDEBIT ₹450\nTransaction ID T2612241015\nUTR No. 436512345678\nPaid by XX1234"
        val r = PdfStatementParser.parse("phonepe.pdf", text, null, zone)
        assertEquals(1, r.records.size)
        assertTrue(r.upiApp)
    }

    @Test fun skippedLinesAreCapped() {
        val csv = "Date,Narration,Withdrawal,Deposit\n" + (1..80).joinToString("\n") { "xx/11/2026,${"N".repeat(400)},1.00," }
        val r = StatementImporter.import("a.csv", csv, "1234", zone)
        assertEquals(80, r.skippedRows)
        assertEquals(StatementImporter.MAX_SKIPPED_LINES, r.skippedLines.size)
        assertTrue(r.skippedLines.all { it.length <= StatementImporter.MAX_SKIPPED_LINE_CHARS })
    }
}
