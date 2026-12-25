package com.shubhamy.paisalens.data

import com.shubhamy.paisalens.core.*
import com.shubhamy.paisalens.data.Repository.Outcome
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.time.ZoneId

class RepositoryDeleteTest {
    private val dao = FakeTxnDao()
    private val repo = Repository(dao, DirectTx) { 1_766_600_000_000 }
    private val zone = ZoneId.of("Asia/Kolkata")
    private val t0 = 1_766_550_000_000L

    private fun sms(sender: String, body: String, ts: Long = t0) = (SmsParser.parse(sender, body, ts) as SmsParser.Result.Parsed).record
    private val netflix = "Sent Rs.649.00 From HDFC Bank A/C *1234 To NETFLIX On 24/12/26 Ref 436512340007 Not You? Call 18002586161"

    @Test fun deleteRemovesTxnAndRecordsAndTombstonesHashes() = runBlocking {
        assertEquals(Outcome.ADDED, repo.ingest(sms("AD-HDFCBK", netflix)))
        val id = dao.txns.keys.single()
        val d = repo.delete(listOf(id))!!
        assertTrue(dao.txns.isEmpty())
        assertTrue(dao.recs.isEmpty())
        assertTrue(d.records.single().rawHash in dao.tombstones)
        assertEquals(1, d.count)
    }

    @Test fun reingestingTheSameSmsAfterDeleteDoesNothing() = runBlocking {
        val r = sms("AD-HDFCBK", netflix)
        repo.ingest(r)
        repo.delete(dao.txns.keys.toList())
        assertEquals(Outcome.DELETED, repo.ingest(r))
        // The inbox copy of a live SMS carries a slightly different time (different rawHash): still blocked.
        assertEquals(Outcome.DELETED, repo.ingest(sms("AD-HDFCBK", netflix, t0 + 40_000)))
        assertEquals(1, repo.ingestAll(listOf(r))[Outcome.DELETED])
        assertTrue(dao.txns.isEmpty())
        // The same text well past the redelivery window still carries the same UPI reference, so it
        // is the same (deleted) payment, not a new one.
        assertEquals(Outcome.DELETED, repo.ingest(sms("AD-HDFCBK", netflix, t0 + 31 * 60_000)))
        // A different payment from the same sender still comes in.
        assertEquals(Outcome.ADDED, repo.ingest(sms("AD-HDFCBK", netflix.replace("649.00", "199.00").replace("436512340007", "436512340099"), t0 + 60_000)))
    }

    @Test fun reimportingTheSameStatementRowAfterDeleteDoesNothing() = runBlocking {
        val csv = "Date,Narration,Withdrawal,Deposit\n24/12/2026,UPI-ZEPTO-436512345000,99.00,\n24/12/2026,UPI-BLINKIT-436512345001,250.00,\n"
        val rows = StatementImporter.import("a.csv", csv, "1234", zone).records
        assertEquals(2, repo.ingestAll(rows)[Outcome.ADDED])
        val zepto = dao.txns.values.single { it.amountPaise == 99_00L }
        repo.delete(listOf(zepto.id))
        val again = repo.ingestAll(StatementImporter.import("renamed.csv", csv, "1234", zone).records)
        assertEquals(1, again[Outcome.DELETED])
        assertEquals(1, again[Outcome.DUPLICATE])
        assertEquals(1, dao.txns.size)
    }

    @Test fun undoRestoresEverythingAndReingestDedupesNormally() = runBlocking {
        val r = sms("AD-HDFCBK", netflix)
        repo.ingest(r)
        val id = dao.txns.keys.single()
        repo.setCategory(id, Category.BILLS, applyToMerchant = false)
        repo.setNote(id, "family plan")
        val before = dao.txns[id]!!
        val beforeRecords = dao.recs.values.toList()
        val d = repo.delete(listOf(id))!!
        repo.undoDelete(d)
        assertEquals(before, dao.txns[id])
        assertEquals(beforeRecords, dao.recs.values.toList())
        assertTrue(dao.tombstones.isEmpty())
        assertEquals(Outcome.DUPLICATE, repo.ingest(r))
        assertEquals(1, dao.txns.size)
    }

    @Test fun deletingOneSideOfATransferClearsThePeerAndUndoRelinks() = runBlocking {
        repo.ingest(sms("AD-HDFCBK", "Sent Rs.10000.00 From HDFC Bank A/C *1234 To MY SAVINGS On 24/12/26 Ref 436512349911", t0))
        assertEquals(Outcome.LINKED, repo.ingest(sms("AD-SBIINB", "Rs.10,000.00 credited to A/c XX9876 on 24-12-26 by IMPS UPI Ref 436512349911", t0 + 60_000)))
        val debit = dao.txns.values.single { it.direction == Direction.DEBIT }
        val credit = dao.txns.values.single { it.direction == Direction.CREDIT }
        assertEquals(credit.id, debit.transferPeerId)
        assertEquals(Category.TRANSFER, credit.category)
        val d = repo.delete(listOf(debit.id))!!
        val left = dao.txns[credit.id]!!
        assertNull(left.transferPeerId)
        assertNotEquals(Category.TRANSFER, left.category)
        repo.undoDelete(d)
        assertEquals(credit.id, dao.txns[debit.id]!!.transferPeerId)
        assertEquals(debit.id, dao.txns[credit.id]!!.transferPeerId)
        assertEquals(Category.TRANSFER, dao.txns[credit.id]!!.category)
    }

    @Test fun deletingBothSidesOfATransferTogether() = runBlocking {
        repo.ingest(sms("AD-HDFCBK", "Sent Rs.10000.00 From HDFC Bank A/C *1234 To MY SAVINGS On 24/12/26 Ref 436512349911", t0))
        repo.ingest(sms("AD-SBIINB", "Rs.10,000.00 credited to A/c XX9876 on 24-12-26 by IMPS UPI Ref 436512349911", t0 + 60_000))
        val ids = dao.txns.keys.toList()
        val d = repo.delete(ids)!!
        assertEquals(2, d.count)
        assertTrue(d.linked.isEmpty())
        assertTrue(dao.txns.isEmpty())
        repo.undoDelete(d)
        assertEquals(2, dao.txns.size)
        assertTrue(dao.txns.values.all { it.transferPeerId != null })
    }

    @Test fun deletingTheOriginalPaymentClearsTheRefundsOffset() = runBlocking {
        val pay = TxnEntity(amountPaise = 499_00, direction = Direction.DEBIT, kind = Kind.PAYMENT, channel = Channel.UPI, timestamp = t0,
            counterparty = "AMAZON", category = Category.SHOPPING, accountLast4 = "9876", ref = null, timeKnown = true)
        val payId = dao.insert(pay)
        dao.insertRecord(RecordEntity(0, payId, Source.SMS, "AD-SBIINB", t0, 499_00, Direction.DEBIT, Kind.PAYMENT, Channel.UPI, null, "9876", "AMAZON", null, "p1", "paid"))
        val refundId = dao.insert(pay.copy(direction = Direction.CREDIT, kind = Kind.REFUND, category = Category.REFUND, offsetOfId = payId, timestamp = t0 + 86_400_000))
        dao.insertRecord(RecordEntity(0, refundId, Source.SMS, "AD-SBIINB", t0 + 86_400_000, 499_00, Direction.CREDIT, Kind.REFUND, Channel.UPI, null, "9876", "AMAZON", null, "r1", "refund"))
        val reviewId = dao.insertReview(ReviewEntity(txnId = refundId, otherTxnId = payId, asTransfer = false, score = 55))
        val d = repo.delete(listOf(payId))!!
        assertNull(dao.txns[refundId]!!.offsetOfId)
        assertFalse(reviewId in dao.reviews)
        repo.undoDelete(d)
        assertEquals(payId, dao.txns[refundId]!!.offsetOfId)
        assertTrue(reviewId in dao.reviews)
    }

    @Test fun deleteOfMissingIdsIsNull() = runBlocking {
        assertNull(repo.delete(listOf(42L)))
    }

    @Test fun notABillDoesNotUndoAHiddenCard() = runBlocking {
        repo.dismiss(Dismissals.hideCard("4002", 1))
        repo.dismiss(Dismissal("card:4002", DismissalKind.NOT_BILL, null, 2))
        assertEquals(DismissalKind.HIDE_CARD.name, dao.dismissalRows["card:4002"]!!.kind)
        repo.dismiss(Dismissals.hideCard("5678", 1))
        repo.undismiss("5678")
        assertTrue("card:5678" in dao.dismissalRows)
        repo.undismiss("card:5678")
        assertFalse("card:5678" in dao.dismissalRows)
    }

    // ---- deleted payments: copies from other sources stay deleted ----

    @Test fun statementRowOfADeletedSmsPaymentIsSkipped() = runBlocking {
        repo.ingest(sms("AD-HDFCBK", netflix))
        repo.delete(dao.txns.keys.toList())
        // Next month's statement has the same payment (same day, amount, account, reference).
        val csv = "Date,Narration,Withdrawal,Deposit\n24/12/2026,UPI-NETFLIX-436512340007,649.00,\n24/12/2026,UPI-ZEPTO-436512345000,99.00,\n"
        val out = repo.ingestAll(StatementImporter.import("dec.csv", csv, "1234", zone).records)
        assertEquals(1, out[Outcome.DELETED])
        assertEquals(1, out[Outcome.ADDED])
        assertEquals(listOf(99_00L), dao.txns.values.map { it.amountPaise })
    }

    @Test fun statementRowWithoutReferenceMatchesByDayAmountAccountAndName() = runBlocking {
        repo.ingest(sms("AD-HDFCBK", netflix))
        repo.delete(dao.txns.keys.toList())
        val csv = "Date,Narration,Withdrawal,Deposit\n24/12/2025,POS NETFLIX COM,649.00,\n27/12/2025,POS NETFLIX COM,649.00,\n"
        val out = repo.ingestAll(StatementImporter.import("dec.csv", csv, "1234", zone).records)
        assertEquals("same day: the deleted payment", 1, out[Outcome.DELETED])
        assertEquals("three days later: a different payment", 1, out[Outcome.ADDED])
    }

    @Test fun samePaymentFromNotificationAfterDeleteIsSkippedButOtherAmountsAreNot() = runBlocking {
        repo.ingest(sms("AD-HDFCBK", netflix))
        repo.delete(dao.txns.keys.toList())
        fun notif(amount: Long, ts: Long) = ParsedRecord(Source.NOTIFICATION, "com.phonepe.app", ts, amount, Direction.DEBIT,
            channel = Channel.UPI, counterparty = "Netflix", rawHash = "n$amount$ts", raw = "Paid to Netflix")
        assertEquals(Outcome.DELETED, repo.ingest(notif(649_00, t0 + 60_000)))
        assertEquals(Outcome.ADDED, repo.ingest(notif(199_00, t0 + 60_000)))
        assertEquals(Outcome.ADDED, repo.ingest(notif(649_00, t0 + 86_400_000)))
    }

    @Test fun undoForgetsTheDeletedPayment() = runBlocking {
        repo.ingest(sms("AD-HDFCBK", netflix))
        val d = repo.delete(dao.txns.keys.toList())!!
        assertTrue(d.tombstones.any { it.startsWith(DeletedPayments.PREFIX) })
        repo.undoDelete(d)
        assertTrue(dao.tombstones.keys.none { it.startsWith(DeletedPayments.PREFIX) })
        val csv = "Date,Narration,Withdrawal,Deposit\n24/12/2026,UPI-NETFLIX-436512340007,649.00,\n"
        assertEquals(1, repo.ingestAll(StatementImporter.import("dec.csv", csv, "1234", zone).records)[Outcome.MERGED])
    }

    @Test fun deletedPaymentKeyRoundTrips() {
        val r = ParsedRecord(Source.SMS, "AD-HDFCBK", t0, 649_00, Direction.DEBIT, Kind.PAYMENT, ref = "436512340007",
            accountLast4 = "1234", counterparty = "Café, Nétflix | ₹", rawHash = "h", raw = "x")
        val key = DeletedPayments.encode(649_00, Direction.DEBIT, Kind.PAYMENT, t0, listOf(r))!!
        val (lo, hi) = DeletedPayments.range(649_00)
        assertTrue(key >= lo && key < hi)
        assertFalse(key >= DeletedPayments.range(6_490).first && key < DeletedPayments.range(6_490).second)
        val c = DeletedPayments.decode(key, -1)!!
        assertEquals(649_00L, c.amountPaise)
        assertEquals("Café, Nétflix | ₹", c.records.single().counterparty)
        assertEquals("436512340007", c.records.single().ref)
        assertEquals("1234", c.records.single().accountLast4)
        assertNull(DeletedPayments.decode("sms~abc", -1))
        // Same text as iOS for the same payment, so backups move between phones.
        assertEquals("pay~1|64900|DEBIT|PAYMENT|1766550000000|SMS,1766550000000,436512340007,1234,436166c3a9,1",
            DeletedPayments.encode(649_00, Direction.DEBIT, Kind.PAYMENT, t0, listOf(r.copy(counterparty = "Café"))))
        assertNull(DeletedPayments.encode(1, Direction.DEBIT, Kind.PAYMENT, t0, listOf(r.copy(source = Source.MANUAL))))
    }
}
