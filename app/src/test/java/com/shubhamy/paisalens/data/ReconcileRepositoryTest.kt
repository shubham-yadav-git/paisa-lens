package com.shubhamy.paisalens.data

import com.shubhamy.paisalens.core.*
import com.shubhamy.paisalens.data.Repository.Outcome
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class ReconcileRepositoryTest {
    private val dao = FakeTxnDao()
    private val repo = Repository(dao, DirectTx) { 1_766_600_000_000 }
    private val zone = ZoneId.systemDefault()
    private val day = LocalDate.of(2026, 11, 20)
    private fun at(d: LocalDate, hour: Int = 10) = d.atTime(hour, 0).atZone(zone).toInstant().toEpochMilli()
    private fun sms(amount: String, who: String, d: LocalDate, ref: String, acct: String = "1234") = (SmsParser.parse("AD-HDFCBK",
        "Sent Rs.$amount From HDFC Bank A/C *$acct To $who On 20/11/26 Ref $ref Not You? Call 18002586161", at(d)) as SmsParser.Result.Parsed).record

    @Test fun reconciledMarkIsClearedByALaterChangeOnOrBeforeItsDay() = runBlocking {
        val cleared = mutableListOf<ReconciliationEntity>()
        repo.onMarksCleared = { cleared += it }
        repo.ingest(sms("649.00", "NETFLIX", day, "436512340007"))
        repo.markReconciled("acct:1234", day.toEpochDay(), 1_000_00)
        // A category or note edit doesn't change what was reconciled.
        val id = dao.txns.keys.single()
        repo.setCategory(id, Category.SHOPPING, applyToMerchant = false)
        repo.setNote(id, "family plan")
        // A payment after the reconciled day, or on another account, doesn't either.
        repo.ingest(sms("99.00", "SPOTIFY", day.plusDays(1), "436512340014"))
        repo.ingest(sms("120.00", "OLA", day.minusDays(2), "436512340021", acct = "9876"))
        assertEquals(1, dao.reconRows.size)
        assertTrue(cleared.isEmpty())
        // A payment that turns up for an earlier day does.
        repo.ingest(sms("250.00", "ZEPTO", day.minusDays(3), "436512340028"))
        assertTrue(dao.reconRows.isEmpty())
        assertEquals(day.toEpochDay(), cleared.single().throughDay)

        // So does deleting a reconciled transaction (and undoing it).
        repo.markReconciled("acct:1234", day.toEpochDay(), null)
        val d = repo.delete(listOf(id))!!
        assertTrue(dao.reconRows.isEmpty())
        repo.markReconciled("acct:1234", day.toEpochDay(), null)
        repo.undoDelete(d)
        assertTrue(dao.reconRows.isEmpty())
        assertEquals(3, cleared.size)
    }

    @Test fun aLinkedCardChangeClearsItsAccountsMark() = runBlocking {
        repo.saveAccount(AccountSetting("acct:1234", "1234", "HDFC", AccountType.SAVINGS, null))
        repo.saveAccount(AccountSetting("acct:9999", "9999", "HDFC", AccountType.DEBIT_CARD, null, linkedTo = "acct:1234"))
        repo.markReconciled("acct:1234", day.toEpochDay(), null)
        val card = (SmsParser.parse("VM-HDFCBK", "Rs.1250.00 spent on your HDFC Bank Debit Card XX9999 at DMART on 18-11-26.", at(day.minusDays(2))) as SmsParser.Result.Parsed).record
        assertEquals(Outcome.ADDED, repo.ingest(card))
        assertTrue(dao.reconRows.isEmpty())
    }

    @Test fun adjustmentClosesTheChainAndIsNotSpending() = runBlocking {
        val id = repo.addAdjustment("1234", -1_200_00, at(day))
        val t = dao.txns[id]!!
        assertEquals(Direction.DEBIT, t.direction)
        assertEquals(1_200_00L, t.amountPaise)
        assertEquals(Category.OTHER, t.category)
        assertTrue(t.categoryLocked && t.excluded)
        assertEquals(Reconcile.ADJUSTMENT_NOTE, t.note)
        val v = t.toView(repo.loadBook())
        assertFalse(v.isSpend); assertFalse(v.counts)
        val r = dao.recs.values.single()
        assertEquals(Reconcile.ADJUSTMENT_SENDER, r.sender)
        // Never matched: a real payment of the same amount the same day stays its own transaction.
        assertEquals(Outcome.ADDED, repo.ingest(sms("1200.00", "RENT", day, "436512340035")))
        assertEquals(2, dao.txns.size)
        // And the report treats it as closing the gap, not as a payment missing from the statement.
        val recs = dao.recs.values.map { Reconcile.Rec(it.txnId, it.source, it.sender, it.timestamp, it.amountPaise, it.direction, it.accountLast4, it.balancePaise, it.raw) }
        val txns = dao.txns.values.map { Reconcile.Txn(it.id, it.amountPaise, it.direction, it.kind, it.timestamp, it.accountLast4, it.excluded) }
        val meta = Reconcile.StatementMeta(1, "acct:1234", "nov.csv", day.toEpochDay(), day.toEpochDay(), 0, -1_200_00, 0, 0, emptyList(), 0)
        val rep = Reconcile.report(Reconcile.Scope("acct:1234", "1234", "x", setOf("1234")), Reconcile.Period(day.toEpochDay(), day.toEpochDay()), txns, recs, emptyList(), meta, zone = zone)
        assertEquals(0, rep.balance!!.differencePaise)
        assertEquals(listOf(dao.txns.keys.max()), rep.notOnStatement)
    }

    @Test fun skippedRowAddedByHandIsAStatementRowAndMatchesItsSms() = runBlocking {
        repo.ingest(sms("500.00", "ATM", day, "436512340042"))
        val line = "20/11/2026,ATM WDL ??? S1AW000123,500.00,,"
        // Same amount, same day, same account: matched to the SMS (merged, or asked when the narration is unclear).
        assertTrue(repo.addStatementRow("nov.csv", "1234", day.toEpochDay(), 500_00, Direction.DEBIT, line) in setOf(Outcome.MERGED, Outcome.ASKED))
        val stmt = dao.recs.values.single { it.source == Source.STATEMENT }
        assertEquals(line, stmt.raw)
        assertEquals("nov.csv", stmt.sender)
        assertEquals("1234", stmt.accountLast4)
        assertEquals(at(day, 12), stmt.timestamp)
        // Adding it twice does nothing.
        assertEquals(Outcome.DUPLICATE, repo.addStatementRow("nov.csv", "1234", day.toEpochDay(), 500_00, Direction.DEBIT, line))
    }

    @Test fun markFailedSticksAndMoveChangesAccount() = runBlocking {
        repo.ingest(sms("649.00", "NETFLIX", day, "436512340049"))
        val id = dao.txns.keys.single()
        val before = repo.markFailed(id)!!
        assertEquals(Kind.FAILED, dao.txns[id]!!.kind)
        assertTrue(dao.txns[id]!!.excluded)
        // A statement row merging into it later keeps it failed.
        repo.ingestAll(StatementImporter.import("nov.csv", "Date,Narration,Withdrawal,Deposit\n20/11/2026,UPI-NETFLIX-436512340049,649.00,\n", "1234", zone).records)
        assertEquals(Kind.FAILED, dao.txns[id]!!.kind)
        repo.restoreKind(before)
        assertEquals(Kind.PAYMENT, dao.txns[id]!!.kind)
        assertFalse(dao.txns[id]!!.excluded)

        repo.moveToAccount(id, "9876")
        assertEquals("9876", dao.txns[id]!!.accountLast4)
        assertTrue(dao.recs.values.filter { it.txnId == id }.all { it.accountLast4 == "9876" })
    }

    @Test fun backupRoundTrip() {
        val marks = listOf(ReconciliationEntity("acct:1234", 20787, 11245075, 1), ReconciliationEntity("acct:9876", 20818, null, 2))
        val imports = listOf(
            StatementImportEntity(3, "acct:1234", "hdfc-nov.pdf", 20758, 20787, 10_000_00, 12_500_00, 30, 1, StatementImportEntity.skippedTextOf(listOf("2026-11-3 \"odd\" row")), 5),
            StatementImportEntity(4, null, null, null, null, null, null, null, null, null, 6),
        )
        val mj = JSONArray(Backup.reconciliationsJson(marks).toString())
        val ij = JSONArray(Backup.statementImportsJson(imports).toString())
        assertEquals(setOf("a", "d", "c", "t"), mj.getJSONObject(0).keys().asSequence().toSet())
        assertEquals(setOf("id", "a", "f", "fd", "td", "o", "c", "r", "s", "st", "t"), ij.getJSONObject(0).keys().asSequence().toSet())
        assertEquals(marks, Backup.reconciliationsFrom(mj))
        assertEquals(imports, Backup.statementImportsFrom(ij))
        assertEquals(listOf("2026-11-3 \"odd\" row"), Backup.statementImportsFrom(ij)[0].toMeta()!!.skippedLines)
        // Older backups have neither.
        assertTrue(Backup.reconciliationsFrom(null).isEmpty())
        assertTrue(Backup.statementImportsFrom(null).isEmpty())
    }
}
