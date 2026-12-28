package com.shubhamy.paisalens.data

import com.shubhamy.paisalens.core.*
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** Reading the payee again for notification rows saved without one. */
class RepairNamesTest {
    private val t = 1_766_550_000_000L
    private val dao = FakeTxnDao()
    private val repo = Repository(dao, DirectTx) { t }

    private fun email(text: String, at: Long = t) = EmailParser.parse("Kotak Bank", "Payment sent", "Payment sent\n$text", at)!!
    private val beneficiary = "Your UPI payment is done. Amount: Rs 105.00 debited from A/c XX2222 Beneficiary Name: TEST PERSON UPI Ref: 600000000105"
    /** As the old parser saved it: no name. */
    private fun unnamed(r: ParsedRecord) = r.copy(counterparty = null)

    @Test fun namesTheRowOnceAndTouchesNothingElse() = runBlocking {
        val r = unnamed(email(beneficiary))
        repo.ingest(r)
        val before = dao.txns.values.single()
        repo.setNote(before.id, "rent")
        repo.setExcluded(before.id, true)
        assertEquals(1, repo.repairNames())
        val after = dao.txns.values.single()
        assertEquals("TEST PERSON", after.counterparty)
        assertEquals("TEST PERSON", dao.recs.values.single().counterparty)
        assertEquals(r.rawHash, dao.recs.values.single().rawHash)
        assertEquals("rent", after.note)
        assertTrue(after.excluded)
        assertEquals(before.timestamp, after.timestamp)
        assertEquals(before.kind, after.kind)
        assertEquals(0, repo.repairNames())
        assertEquals(after, dao.txns.values.single())
        // The same mail again is still the same record.
        assertEquals(Repository.Outcome.DUPLICATE, repo.ingest(email(beneficiary)))
    }

    @Test fun categoryFollowsTheNameUnlessPicked() = runBlocking {
        repo.ingest(unnamed(email("Rs 200.00 debited from A/c XX2222 Merchant Name: SWIGGY Date: 29-12-26")))
        repo.ingest(unnamed(email("Rs 300.00 debited from A/c XX2222 Merchant Name: ZOMATO Date: 29-12-26", t + 86_400_000)))
        val picked = dao.txns.values.single { it.amountPaise == 30000L }
        repo.setCategory(picked.id, Category.RENT, false)
        assertEquals(2, repo.repairNames())
        assertEquals(Category.FOOD, dao.txns.values.single { it.amountPaise == 20000L }.category)
        assertEquals(Category.RENT, dao.txns.values.single { it.amountPaise == 30000L }.category)
    }

    @Test fun aNameAlreadyThereStays() = runBlocking {
        val sms = (SmsParser.parse("AD-KOTAKB", "Sent Rs.105.00 from Kotak Bank AC X2222 to testperson@okaxis on 29-12-26. UPI Ref 600000000105", t) as SmsParser.Result.Parsed).record
        repo.ingest(sms)
        repo.ingest(unnamed(email(beneficiary)))
        val t0 = dao.txns.values.single()
        assertEquals("testperson@okaxis", t0.counterparty)
        assertEquals(0, repo.repairNames())
        assertEquals(t0, dao.txns.values.single())
    }

    @Test fun aNotificationWithNoNameStaysUnnamed() = runBlocking {
        repo.ingest(email("Your account XX2222 has been debited with INR 590.00 on 01-Nov-26."))
        assertEquals(0, repo.repairNames())
        assertNull(dao.txns.values.single().counterparty)
    }

    private fun moneyIn(at: Long) = EmailParser.parse("Kotak Bank", "Money received", "Rs 105.00 credited to A/c XX3333 by IMPS. UPI Ref 600000000999", at)!!

    private suspend fun linkedPair(): Pair<TxnEntity, TxnEntity> {
        repo.ingest(unnamed(email(beneficiary)))
        repo.ingest(moneyIn(t + 60_000))
        val debit = dao.txns.values.single { it.direction == Direction.DEBIT }
        val credit = dao.txns.values.single { it.direction == Direction.CREDIT }
        dao.setLinks(debit.id, credit.id, null); dao.setLinks(credit.id, debit.id, null)
        return debit to credit
    }

    @Test fun aTransferTheUserConfirmedStaysLinked() = runBlocking {
        val (debit, credit) = linkedPair()
        dao.insertReview(ReviewEntity(txnId = credit.id, otherTxnId = debit.id, asTransfer = true, score = 60, resolved = true))
        assertEquals(1, repo.repairNames())
        assertEquals(credit.id, dao.txns[debit.id]!!.transferPeerId)
    }

    /** The existing account rule: a payment naming somebody else is not an own-account transfer. */
    @Test fun anAutomaticTransferLinkGoesWhenTheNameIsSomebodyElse() = runBlocking {
        val (debit, _) = linkedPair()
        assertEquals(1, repo.repairNames())
        assertNull(dao.txns[debit.id]!!.transferPeerId)
    }

    @Test fun aShortenedOwnNameKeepsTheTransferLinked() = runBlocking {
        repo.addSelfId("SHUBHAM YADAV", SelfIdKind.NAME)
        repo.ingest(unnamed(email("Rs 105.00 debited from A/c XX2222 Beneficiary Name: SHUBHAM YAD…")))
        repo.ingest(moneyIn(t + 60_000))
        val debit = dao.txns.values.single { it.direction == Direction.DEBIT }
        val credit = dao.txns.values.single { it.direction == Direction.CREDIT }
        dao.setLinks(debit.id, credit.id, null); dao.setLinks(credit.id, debit.id, null)
        assertEquals(1, repo.repairNames())
        assertEquals("SHUBHAM YAD", dao.txns[debit.id]!!.counterparty)
        assertEquals(credit.id, dao.txns[debit.id]!!.transferPeerId)
    }

    @Test fun aRefundTakesTheRepairedName() = runBlocking {
        repo.ingest(unnamed(email(beneficiary)))
        repo.ingest(email("Rs 105.00 credited to A/c XX2222 towards reversal of UPI transaction", t + 10 * 86_400_000L))
        val debit = dao.txns.values.single { it.direction == Direction.DEBIT }
        val refund = dao.txns.values.single { it.direction == Direction.CREDIT }
        dao.setLinks(refund.id, null, debit.id)
        assertEquals(1, repo.repairNames())
        assertEquals("TEST PERSON", dao.txns[refund.id]!!.counterparty)
    }

    private fun zepto(name: String, at: Long) = email("Rs 654.00 debited from A/c XX2222 towards $name", at)

    private fun shortenedAndWhole(shortFirst: Boolean) = runBlocking {
        val short = zepto("ZEPTO MAR…", t)
        val whole = (SmsParser.parse("AD-KOTAKB", "Rs 654.00 debited from A/c XX2222 towards ZEPTO MARKETPLACE. UPI Ref 600000000027", t + 30_000) as SmsParser.Result.Parsed).record
        assertEquals("ZEPTO MAR", short.counterparty)
        val both = listOf(short.copy(ref = "600000000027"), whole)
        for (r in if (shortFirst) both else both.reversed()) repo.ingest(r)
        assertEquals("ZEPTO MARKETPLACE", dao.txns.values.single().counterparty)
    }

    @Test fun aShortenedNameGivesWayToTheWholeOne() = shortenedAndWhole(shortFirst = true)
    @Test fun aShortenedNameDoesNotReplaceTheWholeOne() = shortenedAndWhole(shortFirst = false)

    /** For every email in the corpus: repair finds the name live parsing found, or none. */
    @Test fun repairNeverDisagreesWithLiveParsing() = runBlocking {
        val file = generateSequence(File("").absoluteFile) { it.parentFile }.map { File(it, "testdata/notification-names.json") }.first { it.exists() }
        val cases = JSONObject(file.readText()).getJSONArray("cases")
        val problems = mutableListOf<String>()
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val live = if (c.getString("type") == "email") EmailParser.parse(c.getString("sender"), c.optString("subject"), c.getString("body"), t)
                else NotificationParser.parse(c.getString("package"), c.optString("title").ifEmpty { null }, c.getString("body"), t)
            if (live == null || live.source != Source.NOTIFICATION) continue
            val again = if (live.sender.startsWith(EmailParser.SENDER_PREFIX)) EmailParser.payee(live.raw, live.sender, live.amountPaise, live.direction)
                else NotificationParser.payee(live.sender, live.raw, live.amountPaise, live.direction)
            if (again != null && again != live.counterparty || again == null && live.counterparty != null) problems += "${c.getString("id")}: live=${live.counterparty} repair=$again"
        }
        assertEquals("", problems.joinToString("\n"))
    }
}
