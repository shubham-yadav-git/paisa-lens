package com.shubhamy.paisalens.core

import org.junit.Assert.*
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

/** Port of the iOS PDF statement tests (OtherParsersTests, PdfImportTests text), plus PhonePe layouts. */
class PdfStatementParserTest {
    private val zone = ZoneId.of("Asia/Kolkata")
    private fun ts(y: Int, m: Int, d: Int, h: Int = 12, mi: Int = 0) = ZonedDateTime.of(y, m, d, h, mi, 0, 0, zone).toInstant().toEpochMilli()

    @Test fun pdfTextWithRunningBalance() {
        val text = """
            Statement of Account  A/c XXXX1234
            Date Narration Value Dt Withdrawal Deposit Balance
            Opening Balance 11,000.00
            24/12/26 UPI-SWIGGY-swiggy@icici-436512345678 24/12/26 450.00 10,550.00
            25/12/26 NEFT CR-ACME PVT LTD-SALARY 25/12/26 85,000.00 95,550.00
            26/12/26 POS 1234 BIG BAZAAR 1,550.00 Dr 94,000.00
            27/12/26 Something odd without balance
        """.trimIndent()
        val rep = PdfStatementParser.parse("s.pdf", text, "1234", zone)
        assertEquals(3, rep.records.size)
        assertEquals(Direction.DEBIT, rep.records[0].direction); assertEquals(45000L, rep.records[0].amountPaise)
        assertEquals("SWIGGY", rep.records[0].counterparty); assertEquals("436512345678", rep.records[0].ref)
        assertEquals(Direction.CREDIT, rep.records[1].direction); assertEquals(8500000L, rep.records[1].amountPaise)
        assertEquals(Direction.DEBIT, rep.records[2].direction); assertEquals(155000L, rep.records[2].amountPaise)
        assertEquals(9400000L, rep.records[2].balancePaise)
        assertEquals(1, rep.skippedRows)
        assertTrue(rep.records.all { it.source == Source.STATEMENT && it.accountLast4 == "1234" && it.timestamp == ts(2026, 12, 24 + rep.records.indexOf(it)) })
    }

    @Test fun ambiguousRowIsSkippedNotGuessed() {
        val rep = PdfStatementParser.parse("s.pdf", "24/12/26 SOME SHOP 450.00 10,550.00", zone = zone)
        assertEquals(0, rep.records.size)
        assertEquals(1, rep.skippedRows)
    }

    /** The same lines the iOS PdfImportTests draws into a PDF. */
    @Test fun plainStatementLines() {
        val text = listOf(
            "Statement of Account  A/c XXXX1234",
            "Date Narration Withdrawal Deposit Balance",
            "Opening Balance 11,000.00",
            "24/12/26 UPI-SWIGGY-swiggy@icici-436512345678 450.00 10,550.00",
            "25/12/26 NEFT CR-ACME PVT LTD-SALARY 85,000.00 95,550.00",
        ).joinToString("\n")
        val rep = PdfStatementParser.parse("s.pdf", text, "1234", zone)
        assertEquals(2, rep.records.size)
        assertEquals(45000L, rep.records.first().amountPaise)
        assertEquals(Direction.DEBIT, rep.records.first().direction)
        assertEquals(Direction.CREDIT, rep.records.last().direction)
    }

    @Test fun wrappedNarrationJoinsTheRowAbove() {
        val text = """
            Opening Balance 1,000.00
            02-12-2026 UPI/DR/436512345678/ZEPTO
            MARKETPLACE PVT/YESB/zepto@ybl 250.00 750.00
        """.trimIndent()
        val rep = PdfStatementParser.parse("s.pdf", text, zone = zone)
        assertEquals(1, rep.records.size)
        assertEquals(Direction.DEBIT, rep.records[0].direction)
        assertEquals(25000L, rep.records[0].amountPaise)
    }

    @Test fun samePdfRowsHashTheSameAcrossImports() {
        val text = "Opening Balance 11,000.00\n24/12/26 UPI-SWIGGY-436512345678 450.00 10,550.00"
        val a = PdfStatementParser.parse("a.pdf", text, "1234", zone).records.single()
        val b = PdfStatementParser.parse("renamed.pdf", text, "1234", zone).records.single()
        assertEquals(a.rawHash, b.rawHash)
    }

    // ---- PhonePe (layout inferred from published samples, not from a real file) ----

    private val phonePeOneLine = """
        Transaction Statement for 98XXXXXX10
        Dec 01, 2026 - Dec 24, 2026
        Date Transaction Details Type Amount
        Dec 24, 2026 10:15 am  Paid to Swiggy  DEBIT ₹499
        Transaction ID T2412241015123456789
        UTR No. 436512345678
        Paid by XXXXXX1234
        Dec 23, 2026 07:40 pm  Received from Rahul Sharma  CREDIT ₹1,250.50
        Transaction ID T2412231940123456789
        UTR No. 436512340000
        Credited to XXXXXX1234
        Page 1 of 1
        This is a system generated statement.
    """.trimIndent()

    @Test fun phonePeStatement() {
        val rep = PdfStatementParser.parse("PhonePe_Statement.pdf", phonePeOneLine, zone = zone)
        assertEquals(2, rep.records.size)
        val paid = rep.records[0]
        assertEquals(49900L, paid.amountPaise); assertEquals(Direction.DEBIT, paid.direction)
        assertEquals("Swiggy", paid.counterparty); assertEquals("436512345678", paid.ref)
        assertEquals("1234", paid.accountLast4); assertEquals(Channel.UPI, paid.channel)
        assertEquals(Source.STATEMENT, paid.source)
        assertEquals(ts(2026, 12, 24, 10, 15), paid.timestamp)
        val got = rep.records[1]
        assertEquals(125050L, got.amountPaise); assertEquals(Direction.CREDIT, got.direction)
        assertEquals("Rahul Sharma", got.counterparty); assertEquals("436512340000", got.ref)
        assertEquals(ts(2026, 12, 23, 19, 40), got.timestamp)
        // The "Dec 01, 2026 - Dec 24, 2026" period line is not a transaction.
        assertEquals(1, rep.skippedRows)
    }

    /** Text extractors often put the time, the description and the amount on separate lines. */
    @Test fun phonePeStatementSplitAcrossLines() {
        val text = """
            Date Transaction Details Type Amount
            Dec 24, 2026
            12:05 pm
            Paid to ZEPTO MARKETPLACE
            DEBIT ₹ 2,340
            Transaction ID T2412241205000000001
            UTR No. 436599990000
            Paid by XXXXXX9876
            Dec 22, 2026 Mobile recharged 98XXXXXX10 DEBIT Rs.299.00
            09:00 am Transaction ID T2412220900000000002
        """.trimIndent()
        val rep = PdfStatementParser.parse("phonepe.pdf", text, accountLast4 = "5555", zone = zone)
        assertEquals(2, rep.records.size)
        assertEquals(234000L, rep.records[0].amountPaise)
        assertEquals("ZEPTO MARKETPLACE", rep.records[0].counterparty)
        assertEquals(ts(2026, 12, 24, 12, 5), rep.records[0].timestamp)
        // The account printed on the row wins; the typed one fills in where none is printed.
        assertEquals("9876", rep.records[0].accountLast4)
        assertEquals("5555", rep.records[1].accountLast4)
        assertEquals(29900L, rep.records[1].amountPaise)
        assertNull(rep.records[1].ref)
        assertEquals(ts(2026, 12, 22, 9, 0), rep.records[1].timestamp)
        assertEquals("Mobile recharged 98XXXXXX10", rep.records[1].counterparty)
    }

    @Test fun phonePeReimportIsStableAndDistinctPerTransaction() {
        val a = PdfStatementParser.parse("a.pdf", phonePeOneLine, zone = zone).records
        val b = PdfStatementParser.parse("b.pdf", phonePeOneLine, zone = zone).records
        assertEquals(a.map { it.rawHash }, b.map { it.rawHash })
        assertNotEquals(a[0].rawHash, a[1].rawHash)
    }

    @Test fun phonePeRefundIsKindRefund() {
        val text = "Dec 20, 2026 08:00 am Received from Refund for order ABC CREDIT ₹120\nUTR No. 436512349999"
        val r = PdfStatementParser.parse("p.pdf", text, zone = zone).records.single()
        assertEquals(Kind.REFUND, r.kind); assertEquals(Direction.CREDIT, r.direction)
    }

    @Test fun singleDigitDayAndMonth() {
        val text = "Opening Balance 1,000.00\n1/12/2026 UPI-ZEPTO-436512345000 100.00 900.00\n2026-1-5 ATM CASH WDL 200.00 700.00"
        val rep = PdfStatementParser.parse("s.pdf", text, zone = zone)
        assertEquals(2, rep.records.size)
        assertEquals(ts(2026, 12, 1), rep.records[0].timestamp)
        assertEquals(ts(2026, 1, 5), rep.records[1].timestamp)
        assertEquals(Kind.CASH_WITHDRAWAL, rep.records[1].kind)
        assertEquals(ts(2026, 3, 7), StatementImporter.parseDate("7-3-26")!!.atZone(zone).toInstant().toEpochMilli())
    }

    @Test fun phonePeWithoutRupeeGlyph() {
        // When the font's ₹ doesn't extract, the amount still follows DEBIT / CREDIT.
        val r = PdfStatementParser.parse("p.pdf", "Dec 24, 2026 10:15 am Paid to Swiggy DEBIT 499\nUTR No. 436512345678", zone = zone).records.single()
        assertEquals(49900L, r.amountPaise)
        val g = PdfStatementParser.parse("p.pdf", "Dec 24, 2026 10:15 am Paid to Swiggy DEBIT \uFFFD 499", zone = zone).records.single()
        assertEquals(49900L, g.amountPaise)
    }

    /** A PhonePe row and the bank statement row for the same UPI payment share the UTR and merge. */
    @Test fun phonePeAndBankStatementRowsMergeOnUtr() {
        val pp = PdfStatementParser.parse("phonepe.pdf", "Dec 24, 2026 10:15 am Paid to Swiggy DEBIT ₹450\nUTR No. 436512345678\nPaid by XXXXXX1234", zone = zone).records.single()
        val bank = PdfStatementParser.parse("bank.pdf", "Opening Balance 11,000.00\n24/12/26 UPI-SWIGGY-swiggy@icici-436512345678 450.00 10,550.00", "1234", zone).records.single()
        val c = Matcher.Candidate(1, bank.amountPaise, bank.direction, bank.kind, bank.timestamp, listOf(bank))
        assertTrue(Matcher.decide(pp, listOf(c), zone) is Matcher.Decision.Merge)
    }

    @Test fun newestFirstStatementWithoutOpeningBalance() {
        // Many net-banking statements list the latest transaction first.
        val text = """
            Date Narration Withdrawal Deposit Balance
            27/12/2026 UPI-ZEPTO-436512345003 99.00 94,451.00
            26/12/2026 POS BIG BAZAAR 1,550.00 94,550.00
            25/12/2026 NEFT CR-ACME PVT LTD-SALARY 85,000.00 96,100.00
            24/12/2026 UPI-SWIGGY-436512345000 450.00 11,100.00
            23/12/2026 UPI-RENT-436512345001 15,000.00 11,550.00
        """.trimIndent()
        val rep = PdfStatementParser.parse("s.pdf", text, "1234", zone)
        assertEquals(listOf(Direction.DEBIT, Direction.DEBIT, Direction.CREDIT, Direction.DEBIT),
            rep.records.map { it.direction })
        assertEquals(listOf(99_00L, 1_550_00L, 85_000_00L, 450_00L), rep.records.map { it.amountPaise })
        // The oldest row has nothing older to compare its balance with: skipped, not guessed.
        assertEquals(1, rep.skippedRows)
    }

    @Test fun serialNumberColumnBeforeTheDate() {
        val text = """
            S No. Value Date Transaction Date Cheque Number Transaction Remarks Withdrawal Amount Deposit Amount Balance
            Opening Balance 20,000.00
            1 01/12/2026 01/12/2026 UPI/436512345000/SWIGGY 450.00 19,550.00
            2 02/12/2026 02/12/2026 UPI/436512345001/Ramesh Kumar 2,000.00 21,550.00
            10 03-Dec-2026 03-Dec-2026 ATM WDL 5,000.00 16,550.00
        """.trimIndent()
        val rep = PdfStatementParser.parse("icici.pdf", text, "1234", zone)
        assertEquals(3, rep.records.size)
        assertEquals(listOf(Direction.DEBIT, Direction.CREDIT, Direction.DEBIT), rep.records.map { it.direction })
        assertEquals(listOf(ts(2026, 12, 1, 9), ts(2026, 12, 2, 9), ts(2026, 12, 3, 9)).map { it / 86_400_000 }, rep.records.map { it.timestamp / 86_400_000 })
    }

    @Test fun summaryAtTheEndDoesNotResetTheBalanceChain() {
        val text = """
            Opening Balance 1,000.00
            01/12/2026 UPI-SWIGGY 100.00 900.00
            02/12/2026 UPI-ZOMATO 200.00 700.00
            STATEMENT SUMMARY Opening Balance 1,000.00 Closing Balance 700.00
        """.trimIndent()
        val rep = PdfStatementParser.parse("s.pdf", text, "1234", zone)
        assertEquals(listOf(Direction.DEBIT, Direction.DEBIT), rep.records.map { it.direction })
        assertEquals(0, rep.skippedRows)
    }
}
