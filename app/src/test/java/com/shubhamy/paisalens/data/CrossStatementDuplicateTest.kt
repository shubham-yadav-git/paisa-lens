package com.shubhamy.paisalens.data

import com.shubhamy.paisalens.core.*
import com.shubhamy.paisalens.data.Repository.Outcome
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.ZoneId

/** The same payments in a UPI app's statement and in the bank's statement are counted once. */
class CrossStatementDuplicateTest {
    private val zone = ZoneId.of("Asia/Kolkata")
    private val phonepe = """
        Transaction Statement for 98XXXXXX10
        Dec 01, 2026  Paid to Swiggy  DEBIT  ₹450
        09:15 pm  Transaction ID T2612012115123456789
        UTR No. 436512345000
        Paid by XXXXXXXX1234
        Dec 03, 2026  Paid to Ramesh Kumar  DEBIT  ₹2,000
        10:02 am  Transaction ID T2612031002123456789
        UTR No. 436598765432
        Paid by XXXXXXXX1234
    """.trimIndent()
    private val bankWithRefs = "Date  Narration  Chq./Ref.No.  Value Dt  Withdrawal Amt.  Deposit Amt.  Closing Balance\nOpening Balance 10,000.00\n" +
        "01/12/26  UPI-SWIGGY-SWIGGY@YBL-YESB0YBLUPI-436512345000-PAYMENT  0000436512345000  01/12/26  450.00  9,550.00\n" +
        "03/12/26  UPI-RAMESH KUMAR-RAMESH@OKSBI-SBIN0001234-436598765432-UPI  0000436598765432  03/12/26  2,000.00  7,550.00"
    private val bankNoRefs = "Date  Narration  Withdrawal  Deposit  Balance\nOpening Balance 10,000.00\n" +
        "01/12/2026  UPI/SWIGGY  450.00  9,550.00\n03/12/2026  UPI/RAMESH KUMAR  2,000.00  7,550.00\n" +
        "03/12/2026  UPI/RAMESH KUMAR  2,000.00  5,550.00"

    private fun repo(): Pair<FakeTxnDao, Repository> { val d = FakeTxnDao(); return d to Repository(d, DirectTx) { 1_798_000_000_000 } }

    @Test fun withReferenceNumbersTheyMerge() = runBlocking {
        val (dao, repo) = repo()
        repo.ingestAll(PdfStatementParser.parse("phonepe.pdf", phonepe, null, zone).records)
        val out = repo.ingestAll(PdfStatementParser.parse("hdfc.pdf", bankWithRefs, "1234", zone).records)
        assertEquals(2, out[Outcome.MERGED]); assertEquals(2, dao.txns.size)
    }

    @Test fun withoutReferenceNumbersTheyStillMergeByDayAmountAndName() = runBlocking {
        val (dao, repo) = repo()
        repo.ingestAll(PdfStatementParser.parse("phonepe.pdf", phonepe, null, zone).records)
        val out = repo.ingestAll(PdfStatementParser.parse("hdfc.pdf", bankNoRefs, "1234", zone).records)
        // Swiggy and the first ₹2,000 to Ramesh merge; the bank's second ₹2,000 to Ramesh that day
        // has no PhonePe copy, so it stays a separate payment.
        assertEquals(2, out[Outcome.MERGED])
        assertEquals(1, out[Outcome.ADDED])
        assertEquals(3, dao.txns.size)
    }

    @Test fun twoSamePaymentsOnOneStatementStayTwoPayments() = runBlocking {
        val (dao, repo) = repo()
        val csv = "Date,Narration,Withdrawal,Deposit,Balance\n24/12/2026,UPI/CHAI POINT,20.00,,980.00\n24/12/2026,UPI/CHAI POINT,20.00,,960.00\n"
        val rows = StatementImporter.import("a.csv", csv, "1234", zone).records
        repo.ingestAll(rows)
        assertEquals(2, dao.txns.size)
    }

    @Test fun reimportingTheSameStatementUnderAnotherNameWithoutAccountDoesNotDuplicate() = runBlocking {
        val (dao, repo) = repo()
        repo.ingestAll(PdfStatementParser.parse("dec.pdf", bankNoRefs, "1234", zone).records)
        // Same file again, renamed, and this time without the account digits (different row hashes).
        val out = repo.ingestAll(PdfStatementParser.parse("dec (1).pdf", bankNoRefs, null, zone).records)
        assertEquals(3, dao.txns.size)
        assertEquals(0, out[Outcome.ADDED] ?: 0)
    }
}
