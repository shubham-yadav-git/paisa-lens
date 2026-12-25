package com.shubhamy.paisalens.data

import com.shubhamy.paisalens.core.*
import com.shubhamy.paisalens.data.Repository.Outcome
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class AiRepositoryTest {
    private val dao = FakeTxnDao()
    private val repo = Repository(dao, DirectTx) { 1_766_600_000_000 }
    private val t0 = 1_766_550_000_000L

    @Test fun acceptedRecordDedupesAgainstAnExistingSmsOfTheSamePayment() = runBlocking {
        // The bank's own SMS for the payment was read normally …
        val sms = (SmsParser.parse("AD-HDFCBK", "Sent Rs.2500.00 From HDFC Bank A/C *7710 To RAHUL S On 24/12/26 Ref 436512349911", t0) as SmsParser.Result.Parsed).record
        assertEquals(Outcome.ADDED, repo.ingest(sms))
        // … and a second bank's oddly worded message about the same transfer was skipped, then read by AI.
        val text = "A/C XX7710: INR 2,500.00 trf to RAHUL S, IMPS ref 436512349911. Bal INR 41,220.10"
        repo.addUnparsed("VK-IDFCFB", t0 + 60_000, text)
        val u = dao.unparsedRows.single()
        val c = AiCandidate(true, "2,500.00", "DEBIT", "RAHUL S", null, "7710", "payment", 0.9)
        val r = (AiValidation.validate(c, u.body, u.sender, u.timestamp, u.rawHash) as AiValidation.Result.Accepted).record
        assertEquals(Outcome.MERGED, repo.addAiRead(r, 1))
        assertEquals(1, dao.txns.size)
        assertTrue(u.rawHash in dao.aiRows)
        assertEquals(setOf(1L), dao.dismissedUnparsed)
        // The same message again does nothing.
        assertEquals(Outcome.DUPLICATE, repo.addAiRead(r, 1))
        assertEquals(1, dao.aiRows.size)
    }

    @Test fun newAiRecordIsAddedAndBadged() = runBlocking {
        val text = "Your Kotak A/c x5521 has a txn of INR 1,180.00 at IRCTC on 24-12-2026. Not you? Call 18602662666"
        repo.addUnparsed("JM-KOTAKB", t0, text)
        val u = dao.unparsedRows.single()
        val r = (AiValidation.validate(AiCandidate(true, "1,180.00", "DEBIT", "IRCTC", null, "5521", "payment", 0.9), text, u.sender, t0, u.rawHash)
            as AiValidation.Result.Accepted).record
        assertEquals(Outcome.ADDED, repo.addAiRead(r, 1))
        val id = dao.txns.keys.single()
        assertEquals(listOf(id), dao.observeAiTxnIds().first())
        // Deleted, then read again: the tombstone wins.
        repo.delete(listOf(id))
        assertEquals(Outcome.DELETED, repo.addAiRead(r, 1))
    }

    @Test fun backupRoundTrip() {
        val rows = listOf(AiRecordEntity("abc", 5), AiRecordEntity("def", null))
        val j = JSONArray(Backup.aiRecordsJson(rows).toString())
        assertEquals(setOf("h", "t"), j.getJSONObject(0).keys().asSequence().toSet())
        assertEquals(rows, Backup.aiRecordsFrom(j))
        assertTrue(Backup.aiRecordsFrom(null).isEmpty())
    }
}
