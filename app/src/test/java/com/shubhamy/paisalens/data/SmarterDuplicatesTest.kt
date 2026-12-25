package com.shubhamy.paisalens.data

import com.shubhamy.paisalens.core.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.ZoneId

/** Answers pair questions from a table keyed by the two raw texts. */
private class FakePairReader(
    private val answers: Map<Set<String>, AiPairOpinion> = emptyMap(),
    private val fallback: AiPairOpinion? = null,
    private val status: AiStatus = AiStatus.AVAILABLE,
    private val hang: Boolean = false,
) : MessageReader {
    override suspend fun status() = status
    override suspend fun read(text: String, sender: String, timestamp: Long): AiCandidate? = null
    override suspend fun compare(a: PairSide, b: PairSide): AiPairOpinion? {
        if (hang) awaitCancellation()
        return answers[setOf(a.text, b.text)] ?: fallback
    }
}

/** docs/specs/smarter-duplicates.md: the shared vectors (testdata/duplicates.json) and the iOS tests ported. */
class SmarterDuplicatesTest {
    private val zone = ZoneId.of("Asia/Kolkata")
    private val t0 = 1_796_877_000_000L
    private val aliases = sharedAliases()

    private inner class Env(z: ZoneId = zone) {
        val dao = FakeTxnDao()
        val repo = Repository(dao, DirectTx, z, aliases) { 1_000L }
        val open get() = dao.reviews.values.filter { !it.resolved }.sortedByDescending { it.id }
        val queue = AiPairQueue(CoroutineScope(Dispatchers.Default)) { aliases }
        fun judge(reader: MessageReader) = runBlocking { queue.run(reader) { repo.pairQuestions() }; queue.await() }
    }

    private fun JSONObject.str(k: String) = if (isNull(k)) null else getString(k)
    private fun JSONArray?.objects() = if (this == null) emptyList() else (0 until length()).map { getJSONObject(it) }

    private fun parsed(o: JSONObject): ParsedRecord {
        val source = Source.valueOf(o.getString("source"))
        val r = ParsedRecord(source, o.getString("sender"), o.getLong("timestamp"), o.getLong("amountPaise"), Direction.valueOf(o.getString("direction")),
            Kind.valueOf(o.getString("kind")), Channel.valueOf(o.getString("channel")), o.str("ref"), o.str("accountLast4"), o.str("counterparty"),
            if (o.isNull("balancePaise")) null else o.getLong("balancePaise"),
            rawHashOf(source, o.getString("sender"), o.getLong("timestamp"), o.getString("raw")), o.getString("raw"))
        assertEquals("timeKnown", o.getBoolean("timeKnown"), r.timeKnown)
        return r
    }

    @Test fun sharedVectors() {
        val v = JSONObject(testdata("duplicates.json").readText())
        val cases = v.getJSONArray("cases").objects()
        assertTrue(cases.size >= 27)
        val failures = mutableListOf<String>()
        for (c in cases) runCatching { runCase(c, ZoneId.of(v.getString("zone"))) }.onFailure { failures += "${c.getString("name")}: ${it.message}" }
        println("duplicates.json: ${cases.size - failures.size}/${cases.size} cases pass")
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    private fun runCase(c: JSONObject, z: ZoneId) = runBlocking {
        val env = Env(z)
        val records = c.getJSONArray("records").objects().map(::parsed)
        for ((i, r) in records.withIndex()) {
            env.repo.ingest(r)
            for (l in c.optJSONArray("links").objects().filter { it.getInt("after") == i }) {
                env.repo.saveAccount(AccountSetting(AccountSetting.keyOf(l.getString("card")), l.getString("card"), null, AccountType.DEBIT_CARD, null,
                    linkedTo = AccountSetting.keyOf(l.getString("account"))))
            }
            for (a in c.optJSONArray("answers").objects().filter { it.getInt("after") == i }) {
                env.repo.resolveReview(env.open.firstOrNull() ?: error("no question to answer"), a.getBoolean("accept"))
            }
        }
        val expected = c.getJSONObject("expected")
        if (c.optBoolean("scan")) {
            val result = env.repo.findDuplicates()
            assertEquals("found", expected.getInt("found"), result.found)
            assertEquals("merged", expected.getInt("merged"), result.merged)
        }
        c.optJSONArray("ai")?.let { ai ->
            env.judge(FakePairReader(ai.objects().associate { x ->
                val o = x.getJSONObject("opinion")
                setOf(records[x.getInt("a")].raw, records[x.getInt("b")].raw) to
                    AiPairOpinion(o.getString("samePayment"), o.getString("sameMerchant"), o.getDouble("confidence"), o.getString("reason"))
            }))
        }
        assertEquals("transactions", expected.getInt("txns"), env.dao.txns.size)
        assertEquals("questions", expected.getInt("reviews"), env.open.size)
        val hints = env.repo.hintsFor(env.open, env.queue.hints.value)
        val ordered = AiPairHint.order(env.open) { hints[it.id] }
        expected.optJSONArray("reviewOrder")?.let { want ->
            fun index(txn: Long): Int { val raw = env.dao.recs.values.filter { it.txnId == txn }.sortedBy { it.timestamp }.first().raw; return records.indexOfFirst { it.raw == raw } }
            assertEquals("order", (0 until want.length()).map { i -> want.getJSONArray(i).let { listOf(it.getInt(0), it.getInt(1)) } },
                ordered.map { listOf(index(it.otherTxnId), index(it.txnId)) })
        }
        expected.optJSONArray("hints")?.let { want ->
            assertEquals("hints", (0 until want.length()).map { if (want.isNull(it)) null else want.getString(it) }, ordered.map { hints[it.id]?.text })
        }
    }

    // ---- merging, undo, unmerge ----

    private fun sms(who: String, ts: Long = t0, acct: String = "1234", balance: Long? = null, amount: Long = 500_00, source: Source = Source.SMS): ParsedRecord {
        val raw = "sms $who $ts $acct"
        return ParsedRecord(source, "AD-HDFCBK", ts, amount, Direction.DEBIT, Kind.PAYMENT, Channel.UPI, null, acct, who, balance,
            rawHashOf(source, "AD-HDFCBK", ts, raw), raw)
    }

    private fun row(narration: String, balance: Long? = null) =
        StatementImporter.record("a.csv", narration, 500_00, Direction.DEBIT, t0, null, "1234", balance, narration)

    private val card = AccountSetting("acct:7788", "7788", null, AccountType.DEBIT_CARD, null, linkedTo = "acct:1234")

    @Test fun scanMergeKeepsEditsAndUndoPutsBothBack(): Unit = runBlocking {
        val env = Env()
        env.repo.ingest(sms("BLUE TOKAI", acct = "7788", balance = 4000_00))
        env.repo.ingest(row("UPI-BLUE TOKAI-PAYMENT", balance = 4000_00))
        val ids = env.dao.txns.keys.sorted()
        assertEquals(2, ids.size)
        env.repo.setNote(ids[1], "coffee")
        env.repo.setCategory(ids[1], Category.FOOD, applyToMerchant = false)
        env.repo.saveAccount(card)
        val txns = env.dao.txns.toMap(); val recs = env.dao.recs.toMap()
        val result = env.repo.findDuplicates()
        assertEquals(1, result.merged)
        val merged = env.dao.txns.values.single()
        assertEquals("coffee", merged.note)
        assertEquals(Category.FOOD, merged.category)
        assertTrue(merged.categoryLocked)
        assertTrue(env.repo.undoMerges(result.undo!!))
        assertEquals(txns, env.dao.txns.toMap())
        assertEquals(recs, env.dao.recs.toMap())
        val again = env.repo.findDuplicates()
        assertEquals("an undone merge stays undone", 0, again.merged + again.found)
    }

    @Test fun undoIsRefusedAfterARestore(): Unit = runBlocking {
        val env = Env()
        env.repo.ingest(sms("BLUE TOKAI", acct = "7788", balance = 4000_00))
        env.repo.ingest(row("UPI-BLUE TOKAI-PAYMENT", balance = 4000_00))
        env.repo.saveAccount(card)
        val undo = env.repo.findDuplicates().undo!!
        env.repo.onDataReplaced()
        assertFalse(env.repo.undoMerges(undo))
        assertEquals(1, env.dao.txns.size)
    }

    @Test fun separatedRecordsAreNotMergedOrAskedAgain(): Unit = runBlocking {
        val env = Env()
        env.repo.ingest(sms("BLUE TOKAI", balance = 4000_00))
        assertEquals(Repository.Outcome.MERGED, env.repo.ingest(row("UPI-BLUE TOKAI-PAYMENT", balance = 4000_00)))
        env.repo.unmerge(env.dao.recs.values.last().id)
        assertEquals(2, env.dao.txns.size)
        val result = env.repo.findDuplicates()
        assertEquals(0, result.merged + result.found)
        assertEquals(2, env.dao.txns.size)
    }

    @Test fun deletedPaymentDoesNotSwallowIdenticalRows(): Unit = runBlocking {
        val env = Env()
        env.repo.ingest(sms("CHAI POINT"))
        env.repo.ingest(sms("CHAI POINT", t0 + 45 * 60_000))
        env.repo.delete(env.dao.txns.keys.toList())
        env.repo.ingest(row("UPI-CHAI POINT-PAYMENT"))
        assertEquals("two identical ghosts are ambiguous: the row is added, as before", 1, env.dao.txns.size)
    }

    /** The scan's own copy isn't counted as another movement: two chain-proven payments aren't asked. */
    @Test fun scanChainCountsTheComparedTransactionOnce(): Unit = runBlocking {
        val env = Env()
        env.repo.ingest(sms("BESCOM", t0 - 60 * 60_000, balance = 10_000_00, amount = 100_00))
        env.repo.ingest(sms("SHARMA STORES"))
        env.repo.ingest(sms("SS RETAIL", t0 + 2 * 60_000, source = Source.NOTIFICATION))
        assertEquals("no balance after yet: merged by name-less score", 2, env.dao.txns.size)
        val merged = env.dao.txns.values.first { it.amountPaise == 500_00L }.id
        env.repo.unmerge(env.dao.recs.values.filter { it.txnId == merged }.last().id)
        env.repo.ingest(sms("JIO", t0 + 60 * 60_000, balance = 8_800_00, amount = 200_00))
        env.dao.reviews.clear() // drops the "separated" marker: the scan looks afresh
        val result = env.repo.findDuplicates()
        assertEquals(0, result.found + result.merged)
    }

    /** 3,000 messages with balances, then their statement: the balance chain stays cheap. */
    @Test fun statementOverALongHistoryWithBalances(): Unit = runBlocking {
        val env = Env()
        var balance = 90_000_000_00L
        val messages = mutableListOf<ParsedRecord>(); val rows = mutableListOf<ParsedRecord>()
        for (i in 0 until 3000) {
            val ts = t0 - (3000 - i) * 3 * 3_600_000L
            val amount = (100 + (i * 37) % 4000) * 100L
            balance -= amount
            messages += sms("SWIGGY", ts, balance = balance.takeIf { i % 3 == 0 }, amount = amount)
            rows += StatementImporter.record("a.csv", "UPI-SWIGGY-$i", amount, Direction.DEBIT, ts, null, "1234", null, "row $i")
        }
        env.repo.ingestAll(messages)
        val start = System.currentTimeMillis()
        env.repo.ingestAll(rows)
        println("statement over history: ${System.currentTimeMillis() - start} ms")
        assertEquals(3000, env.dao.txns.size)
    }

    // ---- AI ----

    @Test fun aiOnlyShowsClaimsTheRecordsSupport() {
        fun side(merchant: String?, ref: String? = null) = PairSide("x", 1, t0, true, merchant, ref)
        fun hint(same: String, reason: String, a: PairSide, b: PairSide, confidence: Double = 0.9) =
            AiPairHint.of(AiPairOpinion(same, same, confidence, reason), a, b, aliases)
        assertNull(hint("yes", "merchant legal name", side(null), side("Swiggy")).reason)
        assertNull(hint("yes", "same reference", side("A", "1"), side("B", "2")).reason)
        assertNull(hint("yes", "because I say so", side("A"), side("B")).reason)
        assertNull(hint("yes", "gateway only", side("A"), side("B")).reason)
        assertEquals(AiPairHint.Reason.GATEWAY_ONLY, hint("yes", "gateway only", side("Razorpay"), side("B")).reason)
        assertNull("not sure enough", hint("yes", "same merchant name", side("A"), side("B"), 0.2).text)
        assertNull(hint("maybe", "unsure", side("A"), side("B")).text)
    }

    @Test fun aiAnswerIsReadFromTheJsonObject() {
        val o = AiPairPrompt.parse("Sure:\n{\"samePayment\":\"yes\",\"sameMerchant\":\"unsure\",\"confidence\":0.8,\"reason\":\"same reference\"} done")
        assertEquals(AiPairOpinion("yes", "unsure", 0.8, "same reference"), o)
        assertNull(AiPairPrompt.parse("no idea"))
    }

    @Test fun aiQueueUnavailableCancelledAndReset(): Unit = runBlocking {
        val env = Env()
        env.repo.ingest(sms("SHARMA STORES"))
        env.repo.ingest(row("UPI-SS RETAIL-PAYMENT"))
        assertEquals(1, env.open.size)
        val yes = AiPairOpinion("yes", "yes", 1.0, "unsure")
        env.judge(FakePairReader(fallback = yes, status = AiStatus.UNAVAILABLE))
        assertFalse(env.queue.isRunning.value)
        assertTrue(env.queue.hints.value.isEmpty())
        env.queue.run(FakePairReader(hang = true)) { env.repo.pairQuestions() }
        env.queue.cancel()
        env.queue.await()
        assertFalse(env.queue.isRunning.value)
        assertTrue(env.queue.hints.value.isEmpty())
        env.queue.reset()
        env.judge(FakePairReader(fallback = yes))
        assertEquals(AiPairHint.Verdict.YES, env.repo.hintsFor(env.open, env.queue.hints.value)[env.open[0].id]?.verdict)
        assertEquals("a certain yes still merges nothing", 2, env.dao.txns.size)
        env.queue.reset()
        assertTrue(env.queue.hints.value.isEmpty())
    }

    // ---- learned pairs and backup ----

    @Test fun aYesIsLearnedAndANoKeepsItsAmountAndDay(): Unit = runBlocking {
        for (accept in listOf(true, false)) {
            val env = Env()
            env.repo.ingest(sms("SHARMA STORES"))
            env.repo.ingest(row("UPI-SS RETAIL-PAYMENT"))
            env.repo.resolveReview(env.open[0], accept)
            val p = env.dao.merchantPairs().single()
            assertEquals("sharmastores" to "ssretail", p.a to p.b)
            assertEquals(accept, p.same)
            assertEquals(if (accept) 0L else 500_00L, p.amountPaise)
            assertEquals(if (accept) 0L else Matcher.dayOf(t0, zone), p.day)
        }
    }

    @Test fun backupCarriesMerchantPairs() {
        val list = listOf(MerchantAliasEntity("a1", "b1", 7, same = false, amountPaise = 500_00, day = 20_797), MerchantAliasEntity("c1", "d1", 8))
        val json = Backup.merchantAliasesJson(list)
        assertEquals(setOf("a", "b", "t", "s", "p", "d"), json.getJSONObject(0).keys().asSequence().toSet())
        assertEquals("a \"no\" must not restore as a \"yes\"", list, Backup.merchantAliasesFrom(JSONArray(json.toString())))
        // The shape the spec names, without the flag: a confirmed pair. No key at all: none.
        assertEquals(listOf(MerchantAliasEntity("x1", "y1", 5)), Backup.merchantAliasesFrom(JSONArray("""[{"a":"x1","b":"y1","t":5}]""")))
        assertTrue(Backup.merchantAliasesFrom(null).isEmpty())
    }
}
