package com.shubhamy.paisalens.data

import com.shubhamy.paisalens.core.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

/** Records what the model is asked; answers [answer], or throws. */
private class SummaryReader(var answer: String? = null, val state: AiStatus = AiStatus.AVAILABLE, val pair: AiPairOpinion? = null) : MessageReader {
    var asked: List<String> = emptyList()
    var fails = false
    override suspend fun status() = state
    override suspend fun read(text: String, sender: String, timestamp: Long): AiCandidate? = null
    override suspend fun compare(a: PairSide, b: PairSide) = pair
    override suspend fun summarize(lines: List<String>): String? {
        asked = lines
        if (fails) throw IllegalStateException("model")
        return answer
    }
}

/** docs/specs/explain-transaction.md: the shared vectors (testdata/explain.json) and the iOS tests ported. */
class ExplainTest {
    private val zone = ZoneId.of("Asia/Kolkata")
    private val t0 = 1_796_877_000_000L
    private val now = 1_798_180_200_000L
    private val aliases = sharedAliases()

    private inner class Env(z: ZoneId = zone) {
        val dao = FakeTxnDao()
        val repo = Repository(dao, DirectTx, z, aliases) { 1_000L }
        val txnIds get() = dao.txns.keys.sorted()
        val reasons get() = dao.reasonRows.values.toList()
        val open get() = dao.reviews.values.filter { !it.resolved }.sortedByDescending { it.id }
        suspend fun lines(id: Long) = repo.explain(id, now)
        suspend fun check(id: Long) = repo.checkDuplicates(id, now)
        fun snapshot(): List<Map<*, *>> = listOf(dao.txns.toMap(), dao.recs.toMap(), dao.reviews.toMap(), dao.reasonRows.toMap(), dao.pairRows.toMap())
    }

    private fun JSONObject.str(k: String) = if (isNull(k)) null else getString(k)
    private fun JSONArray?.objects() = if (this == null) emptyList() else (0 until length()).map { getJSONObject(it) }
    private fun JSONArray.strings() = (0 until length()).map { getString(it) }

    private fun parsed(o: JSONObject): ParsedRecord {
        val source = Source.valueOf(o.getString("source"))
        val r = ParsedRecord(source, o.getString("sender"), o.getLong("timestamp"), o.getLong("amountPaise"), Direction.valueOf(o.getString("direction")),
            Kind.valueOf(o.getString("kind")), Channel.valueOf(o.getString("channel")), o.str("ref"), o.str("accountLast4"), o.str("counterparty"),
            if (o.isNull("balancePaise")) null else o.getLong("balancePaise"),
            rawHashOf(source, o.getString("sender"), o.getLong("timestamp"), o.getString("raw")), o.getString("raw"))
        assertEquals("timeKnown", o.getBoolean("timeKnown"), r.timeKnown)
        return r
    }

    private fun Env.txn(records: List<ParsedRecord>, i: Int) = dao.recs.values.firstOrNull { it.rawHash == records[i].rawHash }?.txnId ?: error("record $i")

    @Test fun sharedVectors() {
        val v = JSONObject(testdata("explain.json").readText())
        val cases = v.getJSONArray("cases").objects()
        assertTrue(cases.size >= 22)
        val failures = mutableListOf<String>()
        for (c in cases) runCatching { runCase(c, ZoneId.of(v.getString("zone")), v.getLong("now")) }
            .onFailure { failures += "${c.getString("name")}: ${it.message ?: it}" }
        println("explain.json: ${cases.size - failures.size}/${cases.size} cases pass")
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    private fun runCase(c: JSONObject, z: ZoneId, now: Long) = runBlocking {
        val env = Env(z)
        for (a in c.optJSONArray("accounts").objects()) {
            val last4 = a.getString("last4")
            env.repo.saveAccount(AccountSetting(AccountSetting.keyOf(last4), last4, null,
                if (a.has("type")) AccountType.valueOf(a.getString("type")) else null, if (a.has("nickname")) a.getString("nickname") else null,
                mine = a.optBoolean("mine", true), linkedTo = if (a.has("linkedTo")) AccountSetting.keyOf(a.getString("linkedTo")) else null))
        }
        c.optJSONArray("cardEvents").objects().forEachIndexed { i, e ->
            env.dao.insertCardEvent(CardEventEntity.from(CardEvent(CardEventType.valueOf(e.getString("type")), e.getString("cardLast4"), e.getString("issuer"),
                e.getLong("amountPaise"), null, if (e.has("dueDay")) LocalDate.ofEpochDay(e.getLong("dueDay")) else null, e.getLong("timestamp")), "event$i"))
        }
        val raw = c.getJSONArray("records").objects()
        val records = raw.map(::parsed)
        for ((r, o) in records.zip(raw)) if (o.optBoolean("ai")) env.repo.addAiRead(r, null) else env.repo.ingest(r)
        for (a in c.optJSONArray("actions").objects()) {
            fun record() = env.txn(records, a.getInt("record"))
            when (val what = a.getString("do")) {
                "answer" -> env.repo.resolveReview(env.open.lastOrNull() ?: error("no question"), a.getBoolean("accept"))
                "exclude" -> env.repo.setExcluded(record(), true)
                "category" -> env.repo.setCategory(record(), Category.valueOf(a.getString("category")), a.getBoolean("all"))
                "forgetReasons" -> env.dao.reasonRows.clear()
                "link" -> env.repo.saveAccount(AccountSetting(AccountSetting.keyOf(a.getString("card")), a.getString("card"), null, AccountType.DEBIT_CARD, null,
                    linkedTo = AccountSetting.keyOf(a.getString("account"))))
                "reconcile" -> {
                    val key = AccountSetting.keyOf(a.getString("account"))
                    val day = a.getLong("throughDay")
                    env.repo.addStatementImport(StatementImportEntity(accountKey = key, fileName = a.getString("statement"), fromDay = day - 29, toDay = day,
                        openingPaise = null, closingPaise = null, rows = 1, skipped = 0, skippedText = null, importedAt = 0))
                    env.repo.markReconciled(key, day, null)
                }
                else -> error("unknown action $what")
            }
        }
        val id = env.txn(records, c.getInt("subject"))
        val lines = env.repo.explain(id, now)
        c.optJSONArray("lines")?.let { array ->
            val want = array.objects()
            assertEquals("kinds of ${lines.map { it.text }}", want.map { it.getString("kind") }, lines.map { it.kind.key })
            for ((got, w) in lines.zip(want)) for (text in w.getJSONArray("contains").strings()) assertTrue("\"${got.text}\" lacks \"$text\"", text in got.text)
        }
        c.optJSONObject("check")?.let { want ->
            val before = env.snapshot()
            val got = env.repo.checkDuplicates(id, now)
            val suspects = want.getJSONArray("suspects").objects()
            val ruledOut = want.getJSONArray("ruledOut").objects()
            assertEquals("suspects $got", suspects.map { env.txn(records, it.getInt("record")) }, got.suspects.map { it.otherId })
            assertEquals("ruled out $got", ruledOut.map { env.txn(records, it.getInt("record")) }, got.ruledOut.map { it.otherId })
            for ((s, w) in got.suspects.zip(suspects)) {
                assertEquals("proven", w.getBoolean("proven"), s.proven)
                for ((texts, key) in listOf(s.evidenceFor to "for", s.evidenceAgainst to "against")) {
                    for (e in w.getJSONArray(key).strings()) assertTrue("$texts lacks $e", texts.any { e in it })
                }
                if (w.getJSONArray("against").length() == 0) assertEquals(emptyList<String>(), s.evidenceAgainst)
            }
            for ((r, w) in got.ruledOut.zip(ruledOut)) for (text in w.getJSONArray("contains").strings()) assertTrue("\"${r.text}\" lacks \"$text\"", text in r.text)
            assertEquals("the check changes nothing", before, env.snapshot())
        }
        c.optJSONObject("summary")?.let { want ->
            val model = want.getString("model")
            assertEquals("summary", if (want.getBoolean("shown")) model else null, ExplainSummary.make(lines, SummaryReader(model)))
        }
    }

    // ---- summary ----

    @Test fun summaryGetsOnlyTheLineTextsAndFailuresShowNothing() = runBlocking {
        val env = Env()
        env.repo.ingest(sms("SWIGGY"))
        val lines = env.lines(env.txnIds.single())
        val reader = SummaryReader("You paid Swiggy from your HDFC account.")
        assertEquals(reader.answer, ExplainSummary.make(lines, reader))
        assertEquals(lines.map { it.text }, reader.asked)
        assertFalse("raw messages never reach the model", reader.asked.any { "Sent " in it })
        assertFalse("Sent " in ExplainSummary.prompt(reader.asked))
        reader.fails = true
        assertNull(ExplainSummary.make(lines, reader))
        assertNull(ExplainSummary.make(lines, SummaryReader("Hi", AiStatus.UNAVAILABLE)))
        assertNull(ExplainSummary.make(emptyList(), SummaryReader("Hi")))
    }

    @Test fun summaryAmounts() {
        val lines = listOf("Bank SMS from HDFCBK · 10 Dec, 10:00 am", "Part of a monthly pattern: Netflix about ₹649, 6 times", "HDFC ••1234")
        for (good in listOf("Netflix, about ₹649 each month.", "Netflix charges Rs. 649.00, seen 6 times.", "Paid from HDFC 1234.")) {
            assertEquals(good, ExplainSummary.validate(good, lines))
        }
        for (bad in listOf("About ₹650 a month.", "You paid ₹1,234.", "You paid 1234 rupees.", "That is 3894 in all.", "About six hundred rupees.",
            "About fifty rupees.", "₹6 a month.", "")) {
            assertNull(bad, ExplainSummary.validate(bad, lines))
        }
        assertNull(ExplainSummary.validate(null, lines))
    }

    // ---- actions ----

    private fun sms(who: String, minutes: Long = 0, account: String = "1234", balance: Long? = null, ref: String? = null): ParsedRecord {
        val ts = t0 + minutes * 60_000
        val raw = "Sent $who $ts $account"
        return ParsedRecord(Source.SMS, "AD-HDFCBK", ts, 450_00, Direction.DEBIT, Kind.PAYMENT, Channel.UPI, ref, account, who, balance,
            rawHashOf(Source.SMS, "AD-HDFCBK", ts, raw), raw)
    }

    private fun row(who: String, account: String = "1234", balance: Long? = null, ref: String? = null, minutes: Long = 120): ParsedRecord =
        StatementImporter.record("hdfc.csv", who, 450_00, Direction.DEBIT, t0 + minutes * 60_000, ref, account, balance, "$who 450")

    private fun other(source: Source, sender: String, direction: Direction, account: String?, who: String?, minutes: Long, ref: String? = null): ParsedRecord {
        val raw = "$sender $minutes $direction"
        return ParsedRecord(source, sender, t0 + minutes * 60_000, 450_00, direction, Kind.PAYMENT, Channel.OTHER, ref, account, who, null, raw.sha256(), raw)
    }

    private suspend fun Env.link() = repo.saveAccount(
        AccountSetting(AccountSetting.keyOf("7788"), "7788", null, AccountType.DEBIT_CARD, null, linkedTo = AccountSetting.keyOf("1234")))

    /** Card 7788 linked to 1234 after both copies arrived: two transactions, one payment. */
    private suspend fun planted(env: Env, balance: Long? = null): Pair<Long, Long> {
        env.repo.ingest(sms("SHARMA STORES", account = "7788", balance = balance))
        env.repo.ingest(row("SS RETAIL", balance = balance))
        env.link()
        return env.txnIds.let { it[0] to it[1] }
    }

    @Test fun combineAndUndoRestoreEverything() = runBlocking {
        val env = Env()
        val (a, b) = planted(env)
        env.repo.setNote(b, "lunch")
        val before = env.snapshot()
        // Combined from the newer one's screen: that one stays.
        val undo = env.repo.combine(b, a)!!
        assertEquals(listOf(b), env.txnIds)
        assertEquals(listOf("confirmed"), env.reasons.map { it.code })
        assertEquals(listOf(true), env.dao.pairRows.values.map { it.same })
        assertTrue(env.lines(b).any { it.text == "You confirmed same payment" })
        assertTrue(env.repo.undoMerges(undo))
        assertEquals("everything, the learned answer too", before, env.snapshot())
        assertEquals(listOf(a), env.check(b).suspects.map { it.otherId })
    }

    @Test fun differentPaymentsIsRemembered() = runBlocking {
        val env = Env()
        val (a, b) = planted(env)
        env.repo.keepSeparate(a, b)
        assertEquals(listOf(false), env.dao.pairRows.values.map { it.same })
        val again = env.check(a)
        assertTrue(again.suspects.isEmpty())
        assertEquals(listOf(b), again.ruledOut.map { it.otherId })
        assertTrue(again.ruledOut[0].text, "you said these are different payments" in again.ruledOut[0].text)
        assertEquals(0, env.repo.findDuplicates().found)
    }

    @Test fun openQuestionShowsAsSuspectWithItsReview() = runBlocking {
        val env = Env()
        env.repo.ingest(sms("SHARMA STORES"))
        env.repo.ingest(row("SS RETAIL"))
        val review = env.open.single()
        val check = env.check(review.txnId)
        assertEquals(listOf<Long?>(review.id), check.suspects.map { it.reviewId })
        assertEquals(review.otherTxnId, check.suspects[0].otherId)
    }

    @Test fun aiHintForASuspectWithoutAQuestion() = runBlocking {
        val env = Env()
        val (a, b) = planted(env)
        val queue = AiPairQueue(CoroutineScope(Dispatchers.Default)) { aliases }
        queue.ask(env.repo.pairQuestion(a, b)!!, SummaryReader(pair = AiPairOpinion("yes", "yes", 0.9, "merchant legal name")))
        assertNotNull(env.repo.pairHints(b, listOf(a), queue.hints.value)[a])
        assertEquals("a hint merges nothing", 2, env.txnIds.size)
    }

    @Test fun unmergeAndDeleteKeepReasonsInStep() = runBlocking {
        val env = Env()
        env.repo.ingest(sms("SWIGGY"))
        env.repo.ingest(row("SWIGGY"))
        val id = env.txnIds.single()
        assertEquals(1, env.reasons.size)
        val deleted = env.repo.delete(listOf(id))!!
        assertTrue(env.reasons.isEmpty())
        env.repo.undoDelete(deleted)
        assertEquals(1, env.reasons.size)
        // Separating the first record (the one without a reason) leaves no reason behind either.
        env.repo.unmerge(env.dao.records(id).first().id)
        assertTrue(env.reasons.isEmpty())
        assertEquals(2, env.txnIds.size)
    }

    @Test fun scanMergeRecordsItsReasonAndUndoDropsIt() = runBlocking {
        val env = Env()
        planted(env, balance = 9000_00)
        val before = env.dao.txns.toMap()
        val result = env.repo.findDuplicates()
        assertEquals(1, result.merged)
        assertEquals(listOf("balance"), env.reasons.map { it.code })
        assertTrue(env.repo.undoMerges(result.undo!!))
        assertTrue(env.reasons.isEmpty())
        assertEquals(before, env.dao.txns.toMap())
    }

    /** Two copies of a debit and one credit: the transfer is ambiguous until the copies are combined. */
    private suspend fun ambiguousTransfer(env: Env, balance: Long? = null): List<Long> {
        env.repo.ingest(sms("SHARMA STORES", account = "7788", balance = balance))
        env.repo.ingest(row("SS RETAIL", balance = balance, minutes = 2))
        env.repo.ingest(other(Source.SMS, "AD-SBIINB", Direction.CREDIT, "9876", "Self transfer", 1))
        env.link()
        val debits = env.dao.txns.values.filter { it.direction == Direction.DEBIT }.map { it.id }.sorted()
        assertEquals(2, debits.size)
        assertTrue("two possible partners: not linked", env.dao.txns.values.none { it.transferPeerId != null })
        return debits
    }

    @Test fun undoOfCombineAlsoUnlinksWhatTheMergeMadeUnambiguous() = runBlocking {
        val env = Env()
        val debits = ambiguousTransfer(env)
        val before = env.snapshot()
        val undo = env.repo.combine(debits[0], debits[1])!!
        assertNotNull("linked once there is one partner", env.dao.txns.getValue(debits[0]).transferPeerId)
        assertTrue(env.repo.undoMerges(undo))
        assertEquals(before, env.snapshot())
    }

    @Test fun undoOfScanAlsoUnlinksWhatTheMergeMadeUnambiguous() = runBlocking {
        val env = Env()
        ambiguousTransfer(env, balance = 9000_00)
        // The scan leaves a transaction with an open question alone: drop the "is it a transfer?" one.
        env.dao.reviews.clear()
        val before = env.dao.txns.toMap()
        val result = env.repo.findDuplicates()
        assertEquals(1, result.merged)
        assertTrue(env.dao.txns.values.any { it.transferPeerId != null })
        assertTrue(env.repo.undoMerges(result.undo!!))
        assertEquals(before, env.dao.txns.toMap())
    }

    @Test fun openQuestionOnAProvenPairSaysSo() = runBlocking {
        val env = Env()
        planted(env, balance = 9000_00)
        // Both sides edited: the scan asks instead of merging.
        for (id in env.txnIds) env.repo.setNote(id, "mine")
        assertEquals(1, env.repo.findDuplicates().found)
        val suspect = env.check(env.open.single().txnId).suspects.first()
        assertEquals(env.open.single().id, suspect.reviewId)
        assertTrue(suspect.proven)
    }

    /** A question closed by something other than the user isn't reported as the user's answer. */
    @Test fun resolvedQuestionGivesTheMatchersReason() = runBlocking {
        val env = Env()
        env.repo.ingest(sms("SWIGGY"))
        env.repo.ingest(sms("SWIGGY", minutes = 24 * 60))
        env.repo.ingest(row("SWIGGY"))
        val ids = env.txnIds
        assertEquals(2, ids.size)
        env.repo.keepSeparate(ids[0], ids[1])
        val text = env.check(ids[0]).ruledOut.first().text
        assertTrue(text, "different day" in text)
        assertFalse(text, "you already kept" in text)
    }

    @Test fun bankEmailIsNotCalledSmsOrNotification() = runBlocking {
        val env = Env()
        env.repo.ingest(EmailParser.parse("HDFC Bank <alerts@hdfcbank.net>", "Account alert",
            "Dear Customer, Rs.450.00 has been debited from account **1234 to VPA swiggy@ybl on 10-12-26.", t0)!!)
        val source = env.lines(env.txnIds.single()).first()
        assertTrue(source.text, source.text.startsWith("Bank email from hdfcbank.net"))
    }

    /** The record that showed two others were the same payment is separated: nothing is claimed for it. */
    @Test fun reasonWhosePartnerLeftIsWorkedOutAgain() = runBlocking {
        val env = Env()
        val a = sms("SWIGGY", ref = "436512340007")
        env.repo.ingest(a)
        env.repo.ingest(row("BUNDL TECHNOLOGIES", ref = "436512340007"))
        env.repo.ingest(other(Source.NOTIFICATION, "com.phonepe.app", Direction.DEBIT, null, "Swiggy", 1, ref = "436512340007"))
        val id = env.txnIds.single()
        assertEquals(3, env.dao.records(id).size)
        env.repo.unmerge(env.dao.records(id).first { it.rawHash == a.rawHash }.id)
        // Neither remaining record came over UPI.
        assertEquals(listOf("Same reference 436512340007"), env.lines(id).filter { it.kind == ExplainLine.Kind.MERGE_REASON }.map { it.text })
    }

    /** Two printed balances that differ by the amount rule a pair out. */
    @Test fun consecutivePaymentsOnOneDaySayTheBalanceShowsTwo() = runBlocking {
        val env = Env()
        env.repo.ingest(sms("SWIGGY", balance = 9450_00))
        env.repo.ingest(sms("SWIGGY", minutes = 60, balance = 9000_00))
        val ids = env.txnIds
        assertEquals(2, ids.size)
        val text = env.check(ids[1]).ruledOut.single().text
        assertTrue(text, "60 minutes apart" in text && "the balance shows two payments" in text)
    }

    /** Neither payment prints a balance: the ones before and after show the account moved twice. */
    @Test fun balanceChainAloneSaysTwoPayments() = runBlocking {
        val env = Env()
        fun coffee(minutes: Long, balance: Long) = sms("CHAI POINT", minutes = minutes, balance = balance).copy(amountPaise = 100_00)
        env.repo.ingest(coffee(-60, 10_000_00))
        val a = sms("SWIGGY")
        val b = sms("SWIGGY", minutes = 60)
        env.repo.ingest(a)
        env.repo.ingest(b)
        env.repo.ingest(coffee(120, 9_000_00))
        val id = env.dao.recs.values.first { it.rawHash == b.rawHash }.txnId
        val text = env.check(id).ruledOut.single().text
        assertTrue(text, "the balance shows two payments" in text)
    }

    // ---- storage ----

    @Test fun backupCarriesMergeReasons() = runBlocking {
        val env = Env()
        env.repo.ingest(sms("SWIGGY"))
        env.repo.ingest(row("SWIGGY"))
        val json = Backup.mergeReasonsJson(env.reasons)
        assertEquals("merchant", json.getJSONObject(0).getString("c"))
        assertTrue(listOf("h", "w", "t").all { json.getJSONObject(0).has(it) })
        assertEquals(env.reasons, Backup.mergeReasonsFrom(JSONArray(json.toString())))
        val noPartner = listOf(MergeReasonEntity("x", null, "confirmed", 5))
        assertEquals(noPartner, Backup.mergeReasonsFrom(JSONArray(Backup.mergeReasonsJson(noPartner).toString())))
        // An older backup, and a code from a newer app: no reasons, not an error.
        assertTrue(Backup.mergeReasonsFrom(null).isEmpty())
        assertTrue(Backup.mergeReasonsFrom(JSONArray("""[{"h":"x","c":"later","t":1}]""")).isEmpty())
    }

    @Test fun countingAgreesWithSummaries() {
        for (category in Category.entries) for (direction in Direction.entries) {
            for ((excluded, notMine, kind) in listOf(Triple(false, false, Kind.PAYMENT), Triple(true, false, Kind.PAYMENT),
                Triple(false, true, Kind.PAYMENT), Triple(true, false, Kind.FAILED))) {
                val v = TxnView(1, 1, direction, kind, category, "x", 0, excluded = excluded, notMine = notMine)
                assertEquals(v.isSpend, v.counting == TxnView.Counting.Spending)
                assertEquals(v.isRefund, v.counting == TxnView.Counting.Refund)
                assertEquals(v.isIncome, v.counting == TxnView.Counting.Income)
                if (kind == Kind.FAILED) assertEquals(TxnView.Counting.Failed, v.counting)
            }
        }
    }
}
