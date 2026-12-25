package com.shubhamy.paisalens.core

import com.shubhamy.paisalens.data.DirectTx
import com.shubhamy.paisalens.data.FakeTxnDao
import com.shubhamy.paisalens.data.Repository
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.Instant
import java.time.ZoneId

/** Google Pay statement PDFs (shared fixtures in testdata/, fake names and ids). */
class GooglePayStatementTest {
    private val zone = ZoneId.of("Asia/Kolkata")
    private fun fixture(name: String): String {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "testdata/$name").exists()) dir = dir.parentFile
        return File(dir!!, "testdata/$name").readText()
    }

    private fun check(name: String) {
        val r = PdfStatementParser.parse("gpay.pdf", fixture(name), null, zone)
        assertEquals(name, 4, r.records.size); assertEquals(0, r.skippedRows)
        val (pay, recv, self, small) = r.records
        assertEquals(2_000_00L, pay.amountPaise); assertEquals(Direction.DEBIT, pay.direction)
        assertEquals("RAVI KUMAR", pay.counterparty); assertEquals("1111", pay.accountLast4); assertEquals("600000000001", pay.ref)
        assertEquals(20, Instant.ofEpochMilli(pay.timestamp).atZone(zone).hour)
        assertEquals(Channel.UPI, pay.channel)
        assertEquals(Direction.CREDIT, recv.direction); assertEquals("2222", recv.accountLast4); assertEquals("ASHA SINGH", recv.counterparty)
        assertEquals(Direction.DEBIT, self.direction); assertEquals("1111", self.accountLast4)
        assertTrue(self.counterparty!!.startsWith("Self transfer to")); assertTrue(self.raw, self.raw.contains("XX2222"))
        assertEquals(0, Instant.ofEpochMilli(self.timestamp).atZone(zone).hour)
        assertEquals(450_50L, small.amountPaise)
        // Header totals: sent excludes self transfers.
        assertEquals(2_450_50L, r.records.filter { it.direction == Direction.DEBIT && !it.counterparty!!.startsWith("Self") }.sumOf { it.amountPaise })
        assertEquals(5_000_00L, r.records.filter { it.direction == Direction.CREDIT }.sumOf { it.amountPaise })
    }

    @Test fun readsAppOrder() = check("gpay-statement.txt")
    @Test fun readsLinesRegroupedByPosition() = check("gpay-statement-regrouped.txt")

    @Test fun bothOrdersGiveTheSameRows() {
        val a = PdfStatementParser.parse("gpay.pdf", fixture("gpay-statement.txt"), null, zone).records
        val b = PdfStatementParser.parse("gpay.pdf", fixture("gpay-statement-regrouped.txt"), null, zone).records
        assertEquals(a.map { it.raw }, b.map { it.raw })
        assertEquals(a.map { it.rawHash }, b.map { it.rawHash })
    }

    @Test fun mergesWithTheBankSmsOfTheSamePayment() = runBlocking {
        val dao = FakeTxnDao(); val repo = Repository(dao, DirectTx) { 1_798_000_000_000 }
        val ts = java.time.LocalDateTime.of(2026, 6, 2, 20, 22).atZone(zone).toInstant().toEpochMilli()
        val sms = SmsParser.parse("AD-SBIUPI", "Dear UPI user A/C X1111 debited by 2000.00 on date 02Jun26 trf to RAVI KUMAR Refno 600000000001. If not u? call 1800111109. -SBI", ts)!!
        repo.ingestAll(listOf((sms as SmsParser.Result.Parsed).record))
        val out = repo.ingestAll(PdfStatementParser.parse("gpay.pdf", fixture("gpay-statement.txt"), null, zone).records)
        assertEquals(1, out[Repository.Outcome.MERGED])
        assertEquals(4, dao.txns.size)
    }
}
