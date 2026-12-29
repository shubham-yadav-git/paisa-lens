package com.shubhamy.paisalens.data

import androidx.room.withTransaction
import com.shubhamy.paisalens.core.*
import com.shubhamy.paisalens.core.Matcher.Decision
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Runs a block in one database transaction (Room's withTransaction; a plain call in JVM tests). */
interface TxRunner { suspend fun <R> run(block: suspend () -> R): R }

/** All writes go through here so the matcher always sees a consistent database. */
class Repository(
    val dao: TxnDao,
    private val tx: TxRunner,
    private val zone: java.time.ZoneId = java.time.ZoneId.systemDefault(),
    private val merchants: MerchantAliases? = null,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** The built-in alias table (the app's asset, loaded at start). */
    private val aliases get() = merchants ?: MerchantAliases.shared

    constructor(db: AppDatabase) : this(db.txns(), object : TxRunner {
        override suspend fun <R> run(block: suspend () -> R): R = db.withTransaction { block() }
    })

    private val lock = Mutex()

    /** Set when a merged copy brought a name to a transfer (or transfer question): [ingest] then re-derives ([ingestAll] always does). */
    private var namedATransfer = false

    /** [DELETED]: the user deleted this record before (tombstone), so it is not added again. */
    enum class Outcome { ADDED, MERGED, LINKED, ASKED, DUPLICATE, DELETED }

    // ---- the user's accounts ----

    /** Cached [AccountBook]; null after anything it is built from changes. */
    @Volatile private var bookCache: AccountBook? = null

    /** The user's accounts (stored edits + self IDs + auto-detected), for the matcher, categoriser and summaries. */
    suspend fun loadBook(): AccountBook = bookCache ?: buildBook().also { bookCache = it }

    private suspend fun buildBook(): AccountBook {
        val counts = dao.accountTxnCounts().associate { it.last4 to (it.n to it.lastSeen) }
        val detected = AccountDetect.detect(dao.accountUsage().map { it.toUsage() }, counts, dao.cardEvents().map { it.toEvent() })
        return AccountBook.build(dao.accounts().map { it.toSetting() }, dao.selfIds().mapNotNull { it.toSelfId() }, detected)
    }

    private fun invalidateBook() { bookCache = null }

    suspend fun ingest(record: ParsedRecord): Outcome = lock.withLock {
        tx.run {
            val book = loadBook()
            namedATransfer = false
            val out = ingestLocked(record, book)
            // It may be somebody else's name (5a).
            if (namedATransfer) recomputeLocked()
            // First record on an account the book didn't know: rebuild it and re-derive, so the new account's type applies.
            if (record.accountLast4 != null && book.find(record.accountLast4) == null) {
                invalidateBook()
                if (out != Outcome.DUPLICATE && out != Outcome.DELETED) recomputeLocked()
            }
            out
        }
    }

    suspend fun ingestAll(records: List<ParsedRecord>): Map<Outcome, Int> = lock.withLock {
        val counts = mutableMapOf<Outcome, Int>()
        // Oldest first so live records (SMS) come before later statement rows of the same day.
        for (chunk in records.sortedBy { it.timestamp }.chunked(200)) {
            invalidateBook()
            val book = loadBook()
            tx.run { for (r in chunk) counts.merge(ingestLocked(r, book), 1, Int::plus) }
        }
        // Card events and new accounts can arrive after the payments they explain: re-derive once at the end.
        if ((counts[Outcome.ADDED] ?: 0) + (counts[Outcome.MERGED] ?: 0) + (counts[Outcome.LINKED] ?: 0) + (counts[Outcome.ASKED] ?: 0) > 0) {
            invalidateBook()
            tx.run { recomputeLocked() }
        }
        counts
    }

    /** Every ingestion path (SMS, notifications, email, statements, mbox, shared text) ends here. */
    private suspend fun ingestLocked(record: ParsedRecord, book: AccountBook = AccountBook.EMPTY): Outcome {
        if (dao.anyDeleted(tombstoneChecks(record))) return Outcome.DELETED
        if (dao.hashExists(record.rawHash)) return Outcome.DUPLICATE
        // The same statement row imported before without an account (its hash has a blank account).
        if (record.source == Source.STATEMENT && record.accountLast4 != null &&
            dao.hashExists(rawHashOf(Source.STATEMENT, "", record.timestamp, record.raw.lowercase()))) return Outcome.DUPLICATE
        // A copy of a deleted payment from another source (statement row, email receipt).
        val (lo, hi) = DeletedPayments.range(record.amountPaise)
        val ghosts = dao.deletedKeysBetween(lo, hi).mapIndexedNotNull { i, k -> DeletedPayments.decode(k, -(i + 1L)) }
        val pairs = pairEvidence()
        if (DeletedPayments.matches(record, ghosts, zone, pairs.learned, aliases)) return Outcome.DELETED
        val window = 2 * 86_400_000L
        val near = dao.near(record.amountPaise, record.timestamp - window, record.timestamp + window)
        val byRef = record.ref?.let { dao.withRef(Matcher.normRef(it)) }.orEmpty()
        val txns = (near + byRef).distinctBy { it.id }.sortedBy { it.id }
        val records = if (txns.isEmpty()) emptyMap() else dao.recordsFor(txns.map { it.id }).groupBy { it.txnId }
        // Reconciliation adjustments are bookkeeping, never the same payment as anything.
        val candidates = txns.filterNot { t -> records[t.id].orEmpty().let { r -> r.isNotEmpty() && r.all { it.source == Source.MANUAL && it.sender == Reconcile.ADJUSTMENT_SENDER } } }.map { t ->
            Matcher.Candidate(t.id, t.amountPaise, t.direction, t.kind, t.timestamp, records[t.id].orEmpty().map { it.toParsed() }, linked = t.transferPeerId != null)
        }
        val overrides = overrideMap()
        val nr = record.ref?.let(Matcher::normRef)?.takeIf { it.length >= 6 }
        val evidence = evidenceFor(candidates.map { record to it }, pairs, book) { nr }
        return when (val d = Matcher.decide(record, candidates, zone, book, evidence)) {
            Decision.Duplicate -> Outcome.DUPLICATE
            Decision.New -> { clearMarks(listOfNotNull(dao.get(newTxn(record, overrides, book))), book); Outcome.ADDED }
            is Decision.Merge -> {
                val before = dao.get(d.txnId)
                candidates.firstOrNull { it.txnId == d.txnId }?.let { c ->
                    val (code, with) = Matcher.mergeReason(record, c, book, evidence)
                    dao.putMergeReason(MergeReasonEntity(record.rawHash, with?.rawHash, code.code, clock()))
                }
                dao.insertRecord(RecordEntity.from(d.txnId, record))
                refresh(d.txnId, overrides, book)
                val after = dao.get(d.txnId)
                // A merge that moves the payment (account, day, amount, kind) changes what was reconciled.
                if (before != null && (after == null || before.accountLast4 != after.accountLast4 || before.amountPaise != after.amountPaise ||
                        before.kind != after.kind || dayOf(before.timestamp) != dayOf(after.timestamp))) clearMarks(listOfNotNull(before, after), book)
                if (record.counterparty != null && after != null && (after.transferPeerId != null ||
                        dao.allReviews().any { !it.resolved && it.asTransfer && (it.txnId == after.id || it.otherTxnId == after.id) })) namedATransfer = true
                Outcome.MERGED
            }
            is Decision.Link -> {
                val id = newTxn(record, overrides, book)
                clearMarks(listOfNotNull(dao.get(id)), book)
                val other = dao.get(d.txnId)!!
                val mine = dao.get(id)!!
                when (d.type) {
                    Matcher.LinkType.TRANSFER -> {
                        // Card bill, EMI, wallet top-up or plain transfer, from the two accounts' types.
                        val a = mine.copy(transferPeerId = other.id); val b = other.copy(transferPeerId = id)
                        dao.update(a.copy(category = if (a.categoryLocked) a.category else autoCategory(a, dao.records(a.id), overrides, book, b)))
                        dao.update(b.copy(category = if (b.categoryLocked) b.category else autoCategory(b, dao.records(b.id), overrides, book, a)))
                    }
                    Matcher.LinkType.OFFSET -> {
                        val (credit, debit) = if (mine.direction == Direction.CREDIT) mine to other else other to mine
                        // A reversal SMS rarely names the shop; show the original payment's merchant.
                        dao.update(credit.copy(offsetOfId = debit.id, counterparty = credit.counterparty ?: debit.counterparty,
                            category = if (credit.categoryLocked) credit.category else Category.REFUND))
                    }
                }
                Outcome.LINKED
            }
            is Decision.Ask -> {
                val id = newTxn(record, overrides, book)
                clearMarks(listOfNotNull(dao.get(id)), book)
                dao.insertReview(ReviewEntity(txnId = id, otherTxnId = d.txnId, asTransfer = d.asTransfer, score = d.score))
                Outcome.ASKED
            }
        }
    }

    private suspend fun newTxn(r: ParsedRecord, overrides: Map<String, Category>, book: AccountBook = AccountBook.EMPTY): Long {
        val facts = AccountRules.Facts(r.direction, r.kind, r.accountLast4, r.counterparty, listOfNotNull(r.counterparty), r.raw, channel = r.channel)
        val id = dao.insert(
            TxnEntity(
                amountPaise = r.amountPaise, direction = r.direction, kind = r.kind, channel = r.channel, timestamp = r.timestamp,
                counterparty = r.counterparty, category = AccountRules.category(facts, book, overrides),
                accountLast4 = r.accountLast4, ref = r.ref?.let(Matcher::normRef), timeKnown = r.source != Source.STATEMENT,
            )
        )
        dao.insertRecord(RecordEntity.from(id, r))
        return id
    }

    /** The automatic category of [t] (account rules included); [peer] = the other side of its transfer, if any. */
    private suspend fun autoCategory(t: TxnEntity, recs: List<RecordEntity>, overrides: Map<String, Category>, book: AccountBook, peer: TxnEntity? = null): Category {
        val p = peer ?: t.transferPeerId?.let { dao.get(it) }
        return AccountRules.category(factsOf(t, recs.map { RecordSlim(it.txnId, it.source, it.accountLast4, it.counterparty, it.ref, it.raw) }, p), book, overrides)
    }

    private fun factsOf(t: TxnEntity, recs: List<RecordSlim>, peer: TxnEntity?) = AccountRules.Facts(
        t.direction, t.kind, t.accountLast4, t.counterparty, (listOfNotNull(t.counterparty) + recs.mapNotNull { it.counterparty }).distinct(),
        recs.joinToString("\n") { it.raw }, isOffset = t.offsetOfId != null, hasPeer = t.transferPeerId != null, peerLast4 = peer?.accountLast4,
        channel = t.channel,
    )

    /** Recompute a transaction's best fields from all its records. */
    private suspend fun refresh(txnId: Long, overrides: Map<String, Category>, book: AccountBook = AccountBook.EMPTY) {
        val t = dao.get(txnId) ?: return
        val recs = dao.records(txnId)
        if (recs.isEmpty()) { dao.delete(txnId); return }
        val live = recs.filter { it.source != Source.STATEMENT }
        val name = bestName(recs.mapNotNull { r -> r.counterparty?.let { r to it } })
        // "Failed / reversed" set by the user (reconciliation) sticks.
        val kind = if (t.kind == Kind.FAILED) Kind.FAILED else recs.map { it.kind }.firstOrNull { it != Kind.PAYMENT } ?: Kind.PAYMENT
        val channel = recs.map { it.channel }.firstOrNull { it != Channel.OTHER } ?: Channel.OTHER
        val next = t.copy(
            timestamp = (live.minByOrNull { it.timestamp } ?: recs.first()).timestamp,
            timeKnown = live.isNotEmpty(),
            counterparty = name,
            kind = kind,
            channel = channel,
            accountLast4 = recs.firstNotNullOfOrNull { it.accountLast4 },
            ref = recs.firstNotNullOfOrNull { it.ref },
        )
        // A reversal SMS rarely names the shop; keep the merchant copied from the payment it offsets.
        val named = if (next.counterparty == null && t.offsetOfId != null) next.copy(counterparty = t.counterparty) else next
        dao.update(named.copy(category = if (t.categoryLocked) t.category else autoCategory(named, recs, overrides, book)))
    }

    /** The name a transaction shows. A shortened one ("ZEPTO MAR…") never beats a longer name it begins. */
    private fun bestName(names: List<Pair<RecordEntity, String>>): String? = names.filterNot { (r, n) ->
        PayeeName.isShortened(n, r.raw) && names.any { (_, o) -> o.length > n.length && o.startsWith(n, ignoreCase = true) }
    }.maxByOrNull { nameRank(it.first.source, it.second) }?.second

    private fun nameRank(source: Source, name: String): Int {
        val base = when (source) { Source.NOTIFICATION -> 40; Source.ORDER -> 35; Source.SMS -> 30; Source.STATEMENT -> 20; Source.MANUAL -> 50 }
        return base - (if ('@' in name) 15 else 0) - (if (name.any(Char::isDigit)) 5 else 0)
    }

    private suspend fun overrideMap() = dao.overrides().associate { it.merchantKey to it.category }

    // ---- user actions ----

    suspend fun setCategory(txnId: Long, category: Category, applyToMerchant: Boolean) = lock.withLock {
        tx.run {
            val t = dao.get(txnId) ?: return@run
            dao.update(t.copy(category = category, categoryLocked = true))
            val name = t.counterparty
            if (applyToMerchant && !name.isNullOrBlank()) {
                val key = Categorizer.overrideKey(name, t.direction)
                dao.putOverride(CategoryOverrideEntity(key, category))
                for (other in dao.all()) {
                    if (other.id != txnId && !other.categoryLocked && !other.counterparty.isNullOrBlank() && Categorizer.overrideKey(other.counterparty, other.direction) == key &&
                        other.transferPeerId == null && other.kind == Kind.PAYMENT) dao.update(other.copy(category = category))
                }
            }
        }
    }

    suspend fun setExcluded(txnId: Long, excluded: Boolean) = lock.withLock { dao.get(txnId)?.let { dao.update(it.copy(excluded = excluded)) } }
    suspend fun setNote(txnId: Long, note: String) = lock.withLock { dao.get(txnId)?.let { dao.update(it.copy(note = note.ifBlank { null })) } }

    /** Take one record out of a merged transaction and make it its own transaction. */
    suspend fun unmerge(recordId: Long) = lock.withLock {
        tx.run {
            val r = dao.record(recordId) ?: return@run
            val oldTxn = r.txnId
            if (dao.records(oldTxn).size < 2) return@run
            val o = overrideMap()
            val book = loadBook()
            val p = r.toParsed()
            val id = dao.insert(
                TxnEntity(amountPaise = p.amountPaise, direction = p.direction, kind = p.kind, channel = p.channel, timestamp = p.timestamp,
                    counterparty = p.counterparty, category = AccountRules.category(AccountRules.Facts(p.direction, p.kind, p.accountLast4, p.counterparty, listOfNotNull(p.counterparty), p.raw, channel = p.channel), book, o),
                    accountLast4 = p.accountLast4, ref = p.ref, timeKnown = p.source != Source.STATEMENT)
            )
            val before = dao.get(oldTxn)
            // The moved record's reason goes. If it had none, it was the one the others joined: one of them takes that place.
            val reasons = reasonMap()
            if (r.rawHash in reasons) dao.deleteMergeReason(r.rawHash)
            else {
                val rest = dao.records(oldTxn).filter { it.id != recordId }
                val next = rest.firstOrNull { reasons[it.rawHash]?.withHash == r.rawHash }
                    ?: rest.firstOrNull().takeIf { rest.all { it.rawHash in reasons } }
                if (next != null) dao.deleteMergeReason(next.rawHash)
            }
            dao.moveRecord(recordId, id)
            refresh(oldTxn, o, book)
            // The user split these: never ask (or merge) them again.
            putResolvedReview(oldTxn, id)
            clearMarks(listOfNotNull(before, dao.get(id)), book)
        }
    }

    suspend fun resolveReview(review: ReviewEntity, accept: Boolean) = lock.withLock {
        tx.run {
            val a = dao.get(review.otherTxnId); val b = dao.get(review.txnId)
            if (accept && a != null && b != null) {
                val book = loadBook(); val o = overrideMap()
                if (review.asTransfer) {
                    val a2 = a.copy(transferPeerId = b.id); val b2 = b.copy(transferPeerId = a.id)
                    dao.update(a2.copy(category = if (a2.categoryLocked) a2.category else autoCategory(a2, dao.records(a2.id), o, book, b2)))
                    dao.update(b2.copy(category = if (b2.categoryLocked) b2.category else autoCategory(b2, dao.records(b2.id), o, book, a2)))
                } else {
                    learn(a, b, same = true)
                    mergeLocked(a.id, b.id, o, book, Matcher.MergeCode.CONFIRMED)
                }
            } else if (!accept && !review.asTransfer && a != null && b != null) {
                learn(a, b, same = false)
            }
            dao.resolveReview(review.id)
        }
    }

    // ---- duplicates (docs/specs/smarter-duplicates.md) ----

    private suspend fun candidate(t: TxnEntity, records: List<RecordEntity>? = null) = Matcher.Candidate(
        t.id, t.amountPaise, t.direction, t.kind, t.timestamp, (records ?: dao.records(t.id)).map { it.toParsed() }, linked = t.transferPeerId != null,
    )

    private fun startOfDay(day: Long) = java.time.LocalDate.ofEpochDay(day).atStartOfDay(zone).toInstant().toEpochMilli()

    /** Learned merchant pairs, same and different. */
    private suspend fun pairEvidence(): DuplicateEvidence {
        val all = dao.merchantPairs().map { it.toPair() }
        return DuplicateEvidence(aliases, all.filter { it.same }.map { it.key }.toSet(), all.filter { !it.same }.associateBy { it.key })
    }

    /**
     * What the matcher may consult for these record / candidate pairs. The balance chain and reversals
     * need the database, so they are looked up here, only where the matcher will ask.
     */
    private suspend fun evidenceFor(pairs: List<Pair<ParsedRecord, Matcher.Candidate>>, learned: DuplicateEvidence, book: AccountBook,
                                    everyPair: Boolean = false, normRef: (ParsedRecord) -> String?): DuplicateEvidence {
        val chains = HashMap<Pair<String, Long>, BalanceVerdict>()
        val reversed = HashSet<Pair<String, Long>>()
        var accounts: List<String>? = null
        for ((r, c) in pairs) {
            if (!everyPair && !Matcher.mayBeSame(r, c, normRef(r), zone, book)) continue
            var direct = BalanceEvidence.direct(r, c, book)
            if (direct == BalanceVerdict.SAME && reversedBetween(r, c, book)) { reversed += r.rawHash to c.txnId; direct = BalanceVerdict.UNKNOWN }
            if (direct == BalanceVerdict.UNKNOWN && r.accountLast4 != null) {
                val known = accounts ?: dao.balanceAccounts().also { accounts = it }
                if (known.isNotEmpty()) chains[r.rawHash to c.txnId] = balanceChain(r, c, book, known)
            }
        }
        return DuplicateEvidence(learned.aliases, learned.learned, learned.different,
            chain = { r, c -> chains[r.rawHash to c.txnId] ?: BalanceVerdict.UNKNOWN },
            reversedBetween = { r, c -> (r.rawHash to c.txnId) in reversed })
    }

    /** The balances either side of a record and a candidate on one account: did it move once or twice? */
    private suspend fun balanceChain(r: ParsedRecord, c: Matcher.Candidate, book: AccountBook, known: List<String>): BalanceVerdict {
        val l4 = r.accountLast4 ?: return BalanceVerdict.UNKNOWN
        if (c.accounts.isEmpty()) return BalanceVerdict.UNKNOWN
        val keys = known.filter { book.same(it, l4) }
        if (keys.isEmpty() || !c.accounts.all { book.same(it, l4) }) return BalanceVerdict.UNKNOWN
        val pair = c.records + r
        // Balances printed by the copies themselves are compared directly, not here.
        var start = pair.minOf { it.timestamp }
        var end = pair.maxOf { it.timestamp }
        if (pair.any { !it.timeKnown }) {
            start = startOfDay(dayOf(start))
            end = startOfDay(dayOf(end) + 1) - 1
        }
        val before = dao.balanceBefore(keys, c.txnId, start) ?: return BalanceVerdict.UNKNOWN
        val after = dao.balanceAfter(keys, c.txnId, end) ?: return BalanceVerdict.UNKNOWN
        if (before.txnId == after.txnId) return BalanceVerdict.UNKNOWN
        var otherNet = 0L
        val endDays = listOf(dayOf(before.timestamp), dayOf(after.timestamp))
        val unsure = dao.allReviews().filter { !it.resolved && !it.asTransfer }.flatMapTo(HashSet()) { listOf(it.txnId, it.otherTxnId) }
        for (t in dao.txnsBetween(startOfDay(endDays[0]), startOfDay(endDays[1] + 1) - 1)) {
            if (t.id == c.txnId || t.id == before.txnId || t.kind == Kind.FAILED) continue
            val between = t.timestamp > before.timestamp && t.timestamp <= after.timestamp
            // A day-only movement on an end day could be on either side of that balance.
            val unplaced = !t.timeKnown && dayOf(t.timestamp) in endDays
            if (!between && !unplaced) continue
            // The record's own transaction (the scan compares stored ones) is not "another" movement.
            if (t.amountPaise == r.amountPaise && t.direction == r.direction && dao.records(t.id).any { it.rawHash == r.rawHash }) continue
            val acct = t.accountLast4
            if (acct != null && !book.same(acct, l4)) continue
            // Unplaced, possibly counted twice, or a movement with no account (it could be on this one): no conclusion.
            if (unplaced || t.id in unsure || acct == null) return BalanceVerdict.UNKNOWN
            otherNet += if (t.direction == Direction.CREDIT) t.amountPaise else -t.amountPaise
        }
        return BalanceEvidence.chain(before.balancePaise!!, after.balancePaise!!, otherNet, r.amountPaise, r.direction)
    }

    /** The same amount went back the other way between the two copies (debit, reversal, debit again). */
    private suspend fun reversedBetween(r: ParsedRecord, c: Matcher.Candidate, book: AccountBook): Boolean {
        val lo = minOf(r.timestamp, c.timestamp); val hi = maxOf(r.timestamp, c.timestamp)
        val dayLo = dayOf(lo); val dayHi = dayOf(hi)
        val exact = r.timeKnown && c.records.any { it.timeKnown }
        return dao.near(r.amountPaise, startOfDay(dayLo), startOfDay(dayHi + 1) - 1).any { t ->
            val a = r.accountLast4; val ta = t.accountLast4
            when {
                t.direction == r.direction || t.kind == Kind.FAILED -> false
                a != null && ta != null && !book.same(a, ta) -> false
                exact && t.timeKnown -> t.timestamp in lo..hi
                else -> dayOf(t.timestamp) in dayLo..dayHi
            }
        }
    }

    /** Remembers the merchants of two transactions the user called the same payment, or not. */
    private suspend fun learn(a: TxnEntity, b: TxnEntity, same: Boolean) {
        suspend fun names(id: Long) = dao.records(id).mapNotNull { it.counterparty }.distinct().sorted()
        val day = dayOf(b.timestamp)
        val xs = names(a.id); val ys = names(b.id)
        for (x in xs) for (y in ys) {
            // A numbered name (a QR code, a terminal) loses its digits in the key and would stand for
            // every such shop: never learned as "the same".
            if (same && (MerchantAliases.hasNumber(x) || MerchantAliases.hasNumber(y))) continue
            val k = aliases.pairKey(x, y) ?: continue
            dao.putMerchantPair(MerchantAliasEntity(k.a, k.b, clock(), same, if (same) 0 else b.amountPaise, if (same) 0 else day))
        }
    }

    private suspend fun putResolvedReview(a: Long, b: Long) {
        dao.insertReview(ReviewEntity(txnId = b, otherTxnId = a, asTransfer = false, score = 0, resolved = true))
    }

    /** One payment: [gone]'s records move to [keep], with the note, category, exclusion and links that only [gone] had. */
    private suspend fun mergeLocked(keep: Long, gone: Long, overrides: Map<String, Category>, book: AccountBook, why: Matcher.MergeCode? = null) {
        if (keep == gone) return
        val k = dao.get(keep) ?: return
        val g = dao.get(gone) ?: return
        recordMerge(k, gone, why, book)
        dao.moveRecords(gone, keep)
        var next = k.copy(note = k.note ?: g.note, excluded = k.excluded || g.excluded)
        if (g.categoryLocked && !k.categoryLocked) next = next.copy(category = g.category, categoryLocked = true)
        val peer = g.transferPeerId?.let { dao.get(it) }
        if (next.transferPeerId == null && peer != null && peer.id != keep) {
            next = next.copy(transferPeerId = peer.id)
            dao.update(peer.copy(transferPeerId = keep))
        } else if (peer != null && peer.id != keep && peer.transferPeerId == gone) {
            val free = peer.copy(transferPeerId = null)
            dao.update(free.copy(category = if (free.categoryLocked) free.category else autoCategory(free, dao.records(free.id), overrides, book)))
        }
        next = next.copy(offsetOfId = next.offsetOfId ?: g.offsetOfId.takeUnless { it == keep })
        for (t in dao.linkedTo(listOf(gone))) if (t.offsetOfId == gone && t.id != keep) dao.update(t.copy(offsetOfId = keep))
        dao.update(next)
        dao.delete(gone)
        dao.resolveReviewsFor(gone)
        refresh(keep, overrides, book)
        clearMarks(listOfNotNull(k, g, dao.get(keep)), book)
        // Questions that can no longer be true (keep now has that feed already) are closed.
        for (rv in dao.reviewsFor(listOf(keep))) {
            if (rv.resolved || rv.asTransfer) continue
            val o = dao.get(if (rv.txnId == keep) rv.otherTxnId else rv.txnId) ?: continue
            val me = candidate(dao.get(keep) ?: return)
            if (candidate(o).records.any { !Matcher.mayBeSame(it, me, it.ref?.let(Matcher::normRef), zone, book) }) dao.resolveReview(rv.id)
        }
    }

    private suspend fun reasonMap() = dao.mergeReasons().associateBy { it.rawHash }

    /**
     * The reason for two transactions becoming one, on the record of [gone] that has none yet (the
     * others there already say why they joined). [why] null: from the matcher's rules.
     */
    private suspend fun recordMerge(keep: TxnEntity, gone: Long, why: Matcher.MergeCode?, book: AccountBook) {
        val reasons = reasonMap()
        val moved = dao.records(gone)
        val r = (moved.firstOrNull { it.rawHash !in reasons } ?: moved.firstOrNull())?.toParsed() ?: return
        val c = candidate(keep)
        if (c.records.isEmpty()) return
        val evidence = evidenceFor(moved.map { it.toParsed() to c }, pairEvidence(), book) { Matcher.usableRef(it) }
        var found = Matcher.mergeReason(r, c, book, evidence)
        // A reference or balance may sit on any of the moved records.
        val proofs = setOf(Matcher.MergeCode.REF, Matcher.MergeCode.BALANCE, Matcher.MergeCode.BALANCE_CHAIN)
        for (m in moved) {
            if (m.rawHash == r.rawHash) continue
            val other = Matcher.mergeReason(m.toParsed(), c, book, evidence)
            if (other.first in proofs && other.first < found.first) found = other
        }
        dao.putMergeReason(MergeReasonEntity(r.rawHash, found.second?.rawHash, (why ?: found.first).code, clock()))
    }

    /** [found]: new questions. [merged]: merged because the balances prove it. */
    data class ScanResult(val found: Int, val merged: Int, val undo: MergeUndo?)

    /** What the scan's merges replaced, for [undoMerges]. */
    class MergeUndo internal constructor(
        internal val generation: Int,
        internal val txns: List<TxnEntity>,
        internal val records: List<RecordEntity>,
        internal val reviews: List<ReviewEntity>,
        internal val pairs: List<Pair<Long, Long>>,
        /** Merge reasons (by record hash) and learned merchant pairs as they were (null: there was none). */
        internal val reasons: Map<String, MergeReasonEntity?> = emptyMap(),
        internal val learned: Map<Pair<String, String>, MerchantAliasEntity?> = emptyMap(),
        /** The scan's pairs are not asked about again after Undo; the user's own "combine" leaves everything exactly as it was. */
        internal val keepSeparate: Boolean = true,
    )

    /** The records a merge moves, and their reasons, as they are. */
    private suspend fun beforeMerge(keep: Long, gone: Long): Pair<List<RecordEntity>, Map<String, MergeReasonEntity?>> {
        val recs = dao.records(keep) + dao.records(gone)
        val reasons = reasonMap()
        return recs to recs.associate { it.rawHash to reasons[it.rawHash] }
    }

    /**
     * The old values of everything changed or removed since the copies were taken, including what
     * the account rules did after a merge (a transfer that became unambiguous gets linked).
     */
    private suspend fun changedSince(oldTxns: List<TxnEntity>, oldReviews: List<ReviewEntity>): Pair<List<TxnEntity>, List<ReviewEntity>> {
        val txns = dao.all().associateBy { it.id }
        val reviews = dao.allReviews().associateBy { it.id }
        return oldTxns.filter { txns[it.id] != it }.sortedBy { it.id } to oldReviews.filter { reviews[it.id] != it }.sortedBy { it.id }
    }

    /** Pairs the duplicate logic leaves alone whatever the records say. */
    private fun neverPaired(old: TxnEntity, new: TxnEntity, c: Matcher.Candidate, d: Matcher.Candidate): Matcher.RuledOut? = when {
        old.direction != new.direction -> Matcher.RuledOut.DIRECTION
        // Two sides of a transfer or a refund pair are already explained.
        old.transferPeerId == new.id || old.offsetOfId == new.id || new.offsetOfId == old.id -> Matcher.RuledOut.LINKED
        // Reconciliation adjustments are never matched.
        (c.records + d.records).any { it.source == Source.MANUAL && it.sender == Reconcile.ADJUSTMENT_SENDER } -> Matcher.RuledOut.ADJUSTMENT
        else -> null
    }

    /** Bumped when all data is replaced (restore): an undo from before is void. */
    private var generation = 0

    suspend fun onDataReplaced() = lock.withLock { generation++; invalidateBook(); marksCache = null }

    private class Found(val a: Long, val b: Long, val proven: Boolean, val score: Int, val gap: Long)

    /**
     * "Check for duplicates": the rules run again across stored transactions (same account, ±1 day, same
     * amount). Only balance-proven pairs are merged; the rest become questions. A pair that was ever
     * asked about, or split by the user, is left alone.
     */
    suspend fun findDuplicates(): ScanResult = lock.withLock {
        tx.run {
            val book = loadBook()
            val txns = dao.all()
            val byId = txns.associateBy { it.id }
            val recs = dao.allRecords().groupBy { it.txnId }
            val reviews = dao.allReviews()
            val asked = reviews.mapTo(HashSet()) { AccountRules.key(it.txnId, it.otherTxnId) }
            // One question per transaction at a time.
            val used = reviews.filter { !it.resolved }.flatMapTo(HashSet()) { listOf(it.txnId, it.otherTxnId) }
            val learned = pairEvidence()
            val cache = HashMap<Long, Matcher.Candidate>()
            suspend fun cand(t: TxnEntity) = cache[t.id] ?: candidate(t, recs[t.id].orEmpty()).also { cache[t.id] = it }
            val found = mutableListOf<Found>()
            for (group in txns.groupBy { it.amountPaise }.values) {
                if (group.size < 2) continue
                val list = group.sortedWith(compareBy<TxnEntity> { it.timestamp }.thenBy { it.id })
                for ((i, x) in list.withIndex()) for (j in i + 1 until list.size) {
                    val y = list[j]
                    if (y.timestamp - x.timestamp > 3 * 86_400_000L) break
                    val old = if (x.id < y.id) x else y
                    val new = if (x.id < y.id) y else x
                    if (AccountRules.key(old.id, new.id) in asked) continue
                    val c = cand(old); val d = cand(new)
                    if (neverPaired(old, new, c, d) != null) continue
                    val evidence = evidenceFor(d.records.map { it to c }, learned, book) { r -> r.ref?.let(Matcher::normRef)?.takeIf { it.length >= 6 } }
                    when (val v = Matcher.compare(c, d, zone, book, evidence)) {
                        Matcher.PairVerdict.Distinct -> {}
                        Matcher.PairVerdict.Proven -> found += Found(old.id, new.id, true, Matcher.PROVEN, y.timestamp - x.timestamp)
                        is Matcher.PairVerdict.Suspect -> found += Found(old.id, new.id, false, v.score, y.timestamp - x.timestamp)
                    }
                }
            }
            // A transaction with two proven partners is not proven at all.
            val partners = found.filter { it.proven }.flatMap { listOf(it.a, it.b) }.groupingBy { it }.eachCount()
            fun edited(t: TxnEntity) = t.categoryLocked || t.note != null || t.excluded || t.transferPeerId != null || t.offsetOfId != null
            var asks = 0
            val merges = mutableListOf<Pair<Long, Long>>()
            val beforeRecs = mutableListOf<RecordEntity>()
            val beforeReasons = HashMap<String, MergeReasonEntity?>()
            // Best first, closest in time first: one-to-one.
            val order = compareBy<Found> { if (it.proven) 0 else 1 }.thenByDescending { it.score }.thenBy { it.gap }.thenBy { it.a }.thenBy { it.b }
            for (f in found.sortedWith(order)) {
                if (f.a in used || f.b in used) continue
                val x = byId[f.a] ?: continue
                val y = byId[f.b] ?: continue
                used += f.a; used += f.b
                if (f.proven && partners[f.a] == 1 && partners[f.b] == 1 && !(edited(x) && edited(y))) {
                    val keep = if (edited(y)) y else x
                    val gone = if (keep === y) x else y
                    val (recsBefore, reasonsBefore) = beforeMerge(keep.id, gone.id)
                    beforeRecs += recsBefore
                    beforeReasons.putAll(reasonsBefore)
                    merges += keep.id to gone.id
                    mergeLocked(keep.id, gone.id, overrideMap(), book)
                } else {
                    dao.insertReview(ReviewEntity(txnId = f.b, otherTxnId = f.a, asTransfer = false, score = f.score))
                    asks++
                }
            }
            if (merges.isNotEmpty()) recomputeLocked()
            // [txns] and [reviews] were read before anything was written.
            val undo = if (merges.isEmpty()) null else changedSince(txns, reviews).let { (t, r) -> MergeUndo(generation, t, beforeRecs, r, merges, beforeReasons) }
            ScanResult(asks, merges.size, undo)
        }
    }

    /** Puts the scan's merged transactions back. They are not merged or asked about again. */
    suspend fun undoMerges(u: MergeUndo): Boolean = lock.withLock {
        tx.run {
            if (u.generation != generation || !u.pairs.all { (keep, gone) -> dao.get(keep) != null && dao.get(gone) == null }) return@run false
            val changed = u.txns.mapNotNull { dao.get(it.id) }
            dao.insertTxns(u.txns)
            for (r in u.records) dao.moveRecord(r.id, r.txnId)
            dao.insertReviews(u.reviews)
            for ((hash, x) in u.reasons) if (x == null) dao.deleteMergeReason(hash) else dao.putMergeReason(x)
            for ((key, x) in u.learned) if (x == null) dao.deleteMerchantPair(key.first, key.second) else dao.putMerchantPair(x)
            if (u.keepSeparate) for ((keep, gone) in u.pairs) putResolvedReview(keep, gone)
            clearMarks(changed + u.txns, loadBook())
            true
        }
    }

    // ---- "Why this?" and the check of one transaction (docs/specs/explain-transaction.md) ----

    /** The lines of [txnId]'s "Why this?" section; empty when it's gone. */
    suspend fun explain(txnId: Long, now: Long = clock()): List<ExplainLine> = lock.withLock {
        tx.run {
            val t = dao.get(txnId) ?: return@run emptyList()
            // Fresh: the cached book may predate the first message naming an account's bank.
            val book = buildBook()
            val records = dao.records(txnId).sortedWith(compareBy({ it.timestamp }, { it.id }))
            val overrides = overrideMap()
            val peer = t.transferPeerId?.let { dao.get(it) }
            val slim = records.map { RecordSlim(it.txnId, it.source, it.accountLast4, it.counterparty, it.ref, it.raw) }
            val reasons = dao.mergeReasons().mapNotNull { e -> Matcher.MergeCode.of(e.code)?.let { e.rawHash to MergeReason(e.withHash, it) } }.toMap()
            Explain.transaction(Explain.State(
                t, records, dao.all(), book, AccountRules.decide(factsOf(t, slim, peer), book, overrides), overrides,
                dao.cardEvents().map { it.toEvent() }, AccountRules.cardPayments(dao.cardBillRaws().map { it.toRow() }, book), reasons,
                dao.aiRecords().mapTo(HashSet()) { it.rawHash }, dao.reconciliations().map { Explain.Mark(it.accountKey, it.throughDay) },
                dao.statementImports().mapNotNull { it.toMeta() }, dao.allReviews().filter { !it.resolved },
            ), zone, now)
        }
    }

    /**
     * The "Check for duplicates" logic for one transaction. Changes nothing: proven pairs are
     * only labelled, the user decides.
     */
    suspend fun checkDuplicates(txnId: Long, now: Long = clock()): DuplicateCheck = lock.withLock {
        tx.run {
            val t = dao.get(txnId) ?: return@run DuplicateCheck()
            val mine = candidate(t)
            val words = ExplainWords(zone, now)
            val learned = pairEvidence()
            val book = buildBook()
            val day = dayOf(t.timestamp)
            // ±3 days is the pool to explain; the matcher's own windows still decide.
            val others = dao.near(t.amountPaise, startOfDay(day - 3), startOfDay(day + 4) - 1)
                .filter { it.id != txnId && it.direction == t.direction }
                .sortedWith(compareBy({ kotlin.math.abs(it.timestamp - t.timestamp) }, { it.id }))
            val reviews = dao.allReviews()
            val suspects = mutableListOf<DuplicateCheck.Suspect>()
            val ruledOut = mutableListOf<DuplicateCheck.RuledOut>()
            for (o in others) {
                val theirs = candidate(o)
                // The scan's order: the older transaction first.
                val older = t.id < o.id
                val old = if (older) t else o
                val new = if (older) o else t
                val c = if (older) mine else theirs
                val d = if (older) theirs else mine
                fun out(why: List<Matcher.RuledOut>) { ruledOut += DuplicateCheck.RuledOut(o.id, Explain.ruledOutText(why, t, o, words)) }
                // Every record is asked about, also ones the hard rules refuse: the reason may be the balance.
                val evidence = evidenceFor(d.records.map { it to c }, learned, book, everyPair = true) { Matcher.usableRef(it) }
                val (verdict, why) = Matcher.compareExplained(c, d, zone, book, evidence)
                val proven = verdict == Matcher.PairVerdict.Proven
                fun suspect(reviewId: Long?) {
                    val (pro, con) = Explain.evidence(c, d, proven, book, evidence, zone)
                    suspects += DuplicateCheck.Suspect(o.id, proven, pro, con, reviewId)
                }
                val pair = AccountRules.key(t.id, o.id)
                val asked = reviews.filter { AccountRules.key(it.txnId, it.otherTxnId) == pair }
                val open = asked.firstOrNull { !it.resolved && !it.asTransfer }
                if (open != null) { suspect(open.id); continue }
                val never = neverPaired(old, new, c, d)
                if (never != null) { out(listOf(never)); continue }
                if (asked.isNotEmpty()) {
                    // A resolved question doesn't say who resolved it (a merge closes questions too):
                    // only a learned "different" is the user's word.
                    out(if (d.records.any { Matcher.knownDifferent(it, c, zone, evidence) }) listOf(Matcher.RuledOut.SAID_DIFFERENT)
                        else if (verdict == Matcher.PairVerdict.Distinct) why else listOf(Matcher.RuledOut.ANSWERED))
                    continue
                }
                if (verdict == Matcher.PairVerdict.Distinct) out(why) else suspect(null)
            }
            DuplicateCheck(suspects, ruledOut)
        }
    }

    /** "Same payment — combine": learns the merchants and keeps [keep] (the one on screen). */
    suspend fun combine(keep: Long, other: Long): MergeUndo? = lock.withLock {
        tx.run {
            val k = dao.get(keep) ?: return@run null
            val o = dao.get(other) ?: return@run null
            if (keep == other || k.direction != o.direction) return@run null
            val (recs, reasons) = beforeMerge(keep, other)
            val txns = dao.all()
            val reviews = dao.allReviews()
            val pairs = dao.merchantPairs().associateBy { it.a to it.b }
            learn(k, o, same = true)
            val now = dao.merchantPairs().associateBy { it.a to it.b }
            val learned = (pairs.keys + now.keys).filter { pairs[it] != now[it] }.associateWith { pairs[it] }
            // Answered, for a pair that had been asked.
            val pair = AccountRules.key(keep, other)
            for (rv in reviews) if (!rv.resolved && AccountRules.key(rv.txnId, rv.otherTxnId) == pair) dao.resolveReview(rv.id)
            mergeLocked(keep, other, overrideMap(), loadBook(), Matcher.MergeCode.CONFIRMED)
            recomputeLocked()
            val (changedTxns, changedReviews) = changedSince(txns, reviews)
            MergeUndo(generation, changedTxns, recs, changedReviews, listOf(keep to other), reasons, learned, keepSeparate = false)
        }
    }

    /** "Different payments": remembered, and the pair isn't asked about again. */
    suspend fun keepSeparate(a: Long, b: Long) = lock.withLock {
        tx.run {
            val x = dao.get(minOf(a, b)) ?: return@run
            val y = dao.get(maxOf(a, b)) ?: return@run
            if (a == b) return@run
            learn(x, y, same = false)
            val pair = AccountRules.key(a, b)
            val asked = dao.allReviews().filter { AccountRules.key(it.txnId, it.otherTxnId) == pair }
            if (asked.isEmpty()) putResolvedReview(x.id, y.id)
            for (rv in asked) if (!rv.resolved) dao.resolveReview(rv.id)
        }
    }

    /** Any two transactions as the on-device model is asked about them (null when one is gone). */
    suspend fun pairQuestion(a: Long, b: Long): PairQuestion? = lock.withLock {
        val x = dao.get(a) ?: return@withLock null
        val y = dao.get(b) ?: return@withLock null
        val rx = dao.records(a); val ry = dao.records(b)
        PairQuestion(0, pairKey(rx, ry), side(x, rx) ?: return@withLock null, side(y, ry) ?: return@withLock null)
    }

    /** The model's hint for each of the pairs ([txnId], other) that has one. */
    suspend fun pairHints(txnId: Long, others: List<Long>, hints: Map<String, AiPairHint>): Map<Long, AiPairHint> =
        if (hints.isEmpty()) emptyMap() else others.mapNotNull { o -> hints[pairKey(dao.records(txnId), dao.records(o))]?.let { o to it } }.toMap()

    // ---- on-device AI second opinion ----

    /** A question's cache key: the record hashes of its two transactions. */
    private fun pairKey(a: List<RecordEntity>, b: List<RecordEntity>) = listOf(a, b).map { l -> l.map { it.rawHash }.sorted().joinToString("+") }.sorted().joinToString("|")

    private fun side(t: TxnEntity, recs: List<RecordEntity>): PairSide? {
        // The statement row's text when there is one: it has the narration.
        val r = recs.firstOrNull { it.source == Source.STATEMENT } ?: recs.firstOrNull() ?: return null
        return PairSide(r.raw.take(500), t.amountPaise, t.timestamp, t.timeKnown, t.counterparty, t.ref)
    }

    /** Open "same payment?" questions for the model, oldest first. */
    suspend fun pairQuestions(): List<PairQuestion> = lock.withLock {
        dao.allReviews().filter { !it.resolved && !it.asTransfer }.sortedBy { it.id }.mapNotNull { rv ->
            val a = dao.get(rv.otherTxnId) ?: return@mapNotNull null
            val b = dao.get(rv.txnId) ?: return@mapNotNull null
            val ra = dao.records(a.id); val rb = dao.records(b.id)
            PairQuestion(rv.id, pairKey(ra, rb), side(a, ra) ?: return@mapNotNull null, side(b, rb) ?: return@mapNotNull null)
        }
    }

    /** The model's hint for each of [reviews] that has one. */
    suspend fun hintsFor(reviews: List<ReviewEntity>, hints: Map<String, AiPairHint>): Map<Long, AiPairHint> =
        if (hints.isEmpty()) emptyMap() else reviews.mapNotNull { rv ->
            hints[pairKey(dao.records(rv.otherTxnId), dao.records(rv.txnId))]?.let { rv.id to it }
        }.toMap()

    // ---- deleting transactions ----

    /** What [delete] removed, so [undoDelete] can put it back exactly. */
    data class Deleted(
        val txns: List<TxnEntity>,
        val records: List<RecordEntity>,
        /** Other transactions that pointed at a deleted one (transfer peer / refund), as they were. */
        val linked: List<TxnEntity>,
        val reviews: List<ReviewEntity>,
        val tombstones: List<String>,
        /** The deleted records' merge reasons. */
        val reasons: List<MergeReasonEntity> = emptyList(),
    ) {
        val count get() = txns.size
    }

    /**
     * Deletes the transactions and all their records, and tombstones the records so the same
     * SMS / notification / statement row read again is skipped. Links from other transactions
     * are cleared and review questions about them removed.
     */
    suspend fun delete(ids: Collection<Long>): Deleted? = lock.withLock {
        tx.run {
            val txns = dao.getAll(ids.distinct())
            if (txns.isEmpty()) return@run null
            val idList = txns.map { it.id }
            val idSet = idList.toSet()
            val records = dao.recordsFor(idList)
            val linked = dao.linkedTo(idList).filter { it.id !in idSet }
            val reviews = dao.reviewsFor(idList)
            val now = clock()
            val byTxn = records.groupBy { it.txnId }
            val payments = txns.mapNotNull { t ->
                DeletedPayments.encode(t.amountPaise, t.direction, t.kind, t.timestamp, byTxn[t.id].orEmpty().map { it.toParsed() })
            }
            val tombstones = (records.flatMap { tombstonesOf(it) } + payments).distinct()
            dao.putDeletedHashes(tombstones.map { DeletedHashEntity(it, now) })
            if (reviews.isNotEmpty()) dao.deleteReviews(reviews.map { it.id })
            val why = reasonMap().let { all -> records.mapNotNull { all[it.rawHash] } }
            why.forEach { dao.deleteMergeReason(it.rawHash) }
            dao.deleteRecordsOf(idList)
            dao.deleteTxns(idList)
            val o = overrideMap()
            val book = loadBook()
            for (l in linked) {
                val peerGone = l.transferPeerId in idSet
                dao.setLinks(l.id, l.transferPeerId.takeUnless { it in idSet }, l.offsetOfId.takeUnless { it in idSet })
                // No longer a transfer: categorise it again (unless the user picked the category).
                if (peerGone) refresh(l.id, o, book)
            }
            clearMarks(txns, book)
            Deleted(txns, records, linked, reviews, tombstones, why)
        }
    }

    /** Puts back what [delete] removed (same ids, records, category, note, links) and lifts the tombstones. */
    suspend fun undoDelete(d: Deleted) = lock.withLock {
        tx.run {
            dao.removeDeletedHashes(d.tombstones)
            dao.insertTxns(d.txns)
            d.records.forEach { dao.insertRecord(it) }
            d.reasons.forEach { dao.putMergeReason(it) }
            for (l in d.linked) {
                val cur = dao.get(l.id) ?: continue
                dao.update(cur.copy(transferPeerId = l.transferPeerId, offsetOfId = l.offsetOfId,
                    category = if (cur.categoryLocked) cur.category else l.category))
            }
            if (d.reviews.isNotEmpty()) dao.insertReviews(d.reviews)
            clearMarks(d.txns, loadBook())
        }
    }

    // ---- dismissals ----

    /** Stores a dismissal. "Not a regular bill" on a card bill doesn't undo "Hide this card" (same key). */
    suspend fun dismiss(d: Dismissal) = lock.withLock {
        tx.run {
            val cur = dao.dismissal(d.key)?.toDismissal()
            if (!(cur?.kind == DismissalKind.HIDE_CARD && d.kind == DismissalKind.NOT_BILL)) dao.putDismissal(DismissalEntity.from(d))
        }
    }

    suspend fun undismiss(key: String) = lock.withLock { dao.deleteDismissal(key) }

    /** Every bank SMS the app has kept, read or skipped. */
    suspend fun knownSmsTexts(): Set<String> = dao.knownSmsTexts().toHashSet()

    suspend fun addUnparsed(sender: String, ts: Long, body: String) {
        dao.insertUnparsed(UnparsedEntity(sender = sender, timestamp = ts, body = body, rawHash = rawHashOf(Source.SMS, sender, ts, body)))
    }

    /** Stores a credit-card statement or limit; the same SMS twice is ignored (rawHash). */
    suspend fun addCardEvent(event: CardEvent, sender: String, body: String): Boolean =
        (dao.insertCardEvent(CardEventEntity.from(event, rawHashOf(Source.SMS, sender.trim().uppercase(), event.timestamp, body))) != -1L)
            .also { if (it) invalidateBook() }

    // ---- accounts: edits and the recompute pass ----

    /**
     * Saves the user's edits to one account (nickname, type, bank, mine, link) or a manual account,
     * then re-derives transfer links and categories for existing data, all in one transaction.
     * Returns how many transactions changed.
     */
    suspend fun saveAccount(s: AccountSetting): Int = lock.withLock {
        tx.run {
            val before = loadBook()
            dao.putAccount(AccountEntity.from(s.copy(nickname = s.nickname?.trim()?.takeIf { it.isNotEmpty() }?.take(AccountSetting.MAX_NICKNAME),
                linkedTo = s.linkedTo?.takeIf { it != s.key }, createdAt = if (s.createdAt == 0L) clock() else s.createdAt)))
            invalidateBook()
            recomputeAfterChange(before)
        }
    }

    /** Drops the stored edits of an account (back to auto-detected), or a manual account. */
    suspend fun forgetAccount(key: String): Int = lock.withLock {
        tx.run {
            val before = loadBook()
            dao.deleteAccount(key)
            invalidateBook()
            recomputeAfterChange(before)
        }
    }

    /** Puts an account row back exactly as it was ([prev] null = no row), for undo. */
    suspend fun restoreAccount(key: String, prev: AccountSetting?): Int = lock.withLock {
        tx.run {
            val before = loadBook()
            if (prev == null) dao.deleteAccount(key) else dao.putAccount(AccountEntity.from(prev))
            invalidateBook()
            recomputeAfterChange(before)
        }
    }

    suspend fun addSelfId(value: String, kind: SelfIdKind): Int = lock.withLock {
        val v = SelfId.normalize(value, kind) ?: return@withLock 0
        tx.run {
            dao.putSelfId(SelfIdEntity.from(SelfId(v, kind, clock())))
            invalidateBook()
            recomputeLocked()
        }
    }

    suspend fun removeSelfId(value: String): Int = lock.withLock {
        tx.run {
            dao.deleteSelfId(value)
            invalidateBook()
            recomputeLocked()
        }
    }

    /** Re-derives everything account-driven over existing data (one transaction). Returns how many transactions changed. */
    suspend fun recomputeAccounts(): Int = lock.withLock {
        invalidateBook()
        marksCache = null
        tx.run { recomputeLocked() }
    }

    /**
     * The recompute pass (section 5, rule 8). Derives the target state of every transaction from
     * the current accounts, self IDs and records, and writes only rows that differ:
     *
     *  - Transfer links: a link backed by a shared reference number or by the user accepting
     *    "Is this a transfer?" is the user's / the bank's and is kept. Any other link was made by the
     *    account rules and is dropped when a side is now "Not mine", both sides became one account,
     *    or third-party evidence blocks it ([AccountRules.thirdPartyBlocks]; open questions too).
     *    New qualifying pairs are linked one-to-one; a pair the user said no to never is. An open
     *    question about a pair that gets linked is removed, and asked again if the link goes away.
     *  - Categories: [AccountRules.category] for every row whose category the user didn't pick.
     *
     * Never touches locked categories, notes, exclusions or deletions. Pure in-memory work over
     * one read of txns + records; runs inside the caller's transaction.
     */
    private suspend fun recomputeLocked(): Int = recomputeIds().size

    /** [recomputeLocked], plus transactions on accounts whose "not mine" flag flipped (counted or not, though nothing is written for them). */
    private suspend fun recomputeAfterChange(before: AccountBook): Int {
        val changed = recomputeIds()
        val after = loadBook()
        val flipped = dao.all().filter { it.accountLast4 != null && before.isNotMine(it.accountLast4) != after.isNotMine(it.accountLast4) }.map { it.id }
        return (changed + flipped).toSet().size
    }

    private suspend fun recomputeIds(): Set<Long> {
        val book = loadBook()
        val txns = dao.all()
        if (txns.isEmpty()) return emptySet()
        val byId = HashMap<Long, TxnEntity>(txns.size * 2).apply { txns.forEach { put(it.id, it) } }
        val recs = dao.allRecordsSlim().groupBy { it.txnId }
        val overrides = overrideMap()
        val reviews = dao.allReviews().filter { it.asTransfer }
        val confirmed = reviews.filter { it.resolved }.mapTo(HashSet()) { AccountRules.key(it.txnId, it.otherTxnId) }
        val peer = HashMap<Long, Long?>()
        txns.forEach { peer[it.id] = it.transferPeerId }
        fun refs(t: TxnEntity) = (listOfNotNull(t.ref) + recs[t.id].orEmpty().mapNotNull { it.ref }).toSet()
        fun side(t: TxnEntity) = AccountRules.Side(t.id, t.amountPaise, t.direction, t.kind, t.accountLast4, t.timestamp, !t.timeKnown,
            (listOfNotNull(t.counterparty) + recs[t.id].orEmpty().mapNotNull { it.counterparty }).distinct(), recs[t.id].orEmpty().map { it.raw })
        fun thirdParty(a: TxnEntity, b: TxnEntity) = AccountRules.thirdPartyBlocks(side(a), side(b), book)
        fun live(t: TxnEntity) = recs[t.id].orEmpty().any { it.source == Source.SMS }

        // Open questions the rules no longer ask. Deleted, not resolved: resolved would read as the user's "no".
        val (stale, open) = reviews.filter { !it.resolved }.partition { rv ->
            val a = byId[rv.txnId]; val b = byId[rv.otherTxnId]
            a != null && b != null && thirdParty(a, b)
        }
        if (stale.isNotEmpty()) dao.deleteReviews(stale.map { it.id })

        // 1. Drop automatic links that no longer qualify.
        val reask = mutableListOf<Pair<Long, Long>>()
        for (t in txns) {
            val p = t.transferPeerId?.let { byId[it] } ?: continue
            if (t.id > p.id) continue
            val durable = refs(t).intersect(refs(p)).isNotEmpty() || AccountRules.key(t.id, p.id) in confirmed
            if (durable) continue
            // Account facts undo a link (a side marked not mine, or both sides now one account: linked card),
            // and so does third-party evidence (5a), which also leaves no question behind.
            val third = thirdParty(t, p)
            val broken = book.isNotMine(t.accountLast4) || book.isNotMine(p.accountLast4) ||
                t.accountLast4 != null && p.accountLast4 != null && book.same(t.accountLast4, p.accountLast4)
            if (!broken && !third) continue
            peer[t.id] = null; peer[p.id] = null
            // Today's behaviour without the account rules: ask about a live debit/credit pair minutes apart.
            if (!third && live(t) && live(p) && kotlin.math.abs(t.timestamp - p.timestamp) <= Matcher.LIVE_WINDOW_MS) reask += t.id to p.id
        }
        // 2. Link new pairs between the user's own accounts. A resolved question on an unlinked pair = the user said no.
        val rejected = confirmed.filterTo(HashSet()) { (a, b) -> peer[a] != b }
        val free = txns.filter { peer[it.id] == null }.map(::side)
        val linkedNow = HashSet<Pair<Long, Long>>()
        for ((a, b) in AccountRules.pairs(free, book, rejected, zone)) { peer[a] = b; peer[b] = a; linkedNow += AccountRules.key(a, b) }
        open.filter { AccountRules.key(it.txnId, it.otherTxnId) in linkedNow }.takeIf { it.isNotEmpty() }?.let { dao.deleteReviews(it.map { r -> r.id }) }
        val asked = open.mapTo(HashSet()) { AccountRules.key(it.txnId, it.otherTxnId) }
        for ((a, b) in reask) if (AccountRules.key(a, b) !in asked && peer[a] == null && peer[b] == null)
            dao.insertReview(ReviewEntity(txnId = maxOf(a, b), otherTxnId = minOf(a, b), asTransfer = true, score = Matcher.ASK))

        // 3. Categories, and write what changed.
        val changed = HashSet<Long>()
        for (t in txns) {
            val p = peer[t.id]
            val linked = t.copy(transferPeerId = p)
            val cat = if (t.categoryLocked) t.category
                else AccountRules.category(factsOf(linked, recs[t.id].orEmpty(), p?.let { byId[it] }), book, overrides)
            if (p != t.transferPeerId || cat != t.category) {
                dao.update(linked.copy(category = cat))
                changed += t.id
            }
        }
        return changed
    }

    // ---- names for notification rows saved without one ----

    /**
     * Reads the payee again from the stored text of notification records that have none, after the
     * name rules improve ([PayeeName.VERSION]). Only fills gaps: a transaction that already has a
     * name is left alone, and nothing else about a record (rawHash included) changes. Categories the
     * user picked, notes, exclusions and links stay; the recompute then applies the new names to
     * automatic categories and transfer links. Returns how many transactions got a name.
     */
    suspend fun repairNames(): Int = lock.withLock {
        tx.run {
            val overrides = overrideMap()
            invalidateBook()
            val book = loadBook()
            val found = dao.allRecords().filter { it.source == Source.NOTIFICATION && it.counterparty == null }.mapNotNull { r ->
                val name = if (r.sender.startsWith(EmailParser.SENDER_PREFIX)) EmailParser.payee(r.raw, r.sender, r.amountPaise, r.direction)
                    else NotificationParser.payee(r.sender, r.raw, r.amountPaise, r.direction)
                name?.let { r to it }
            }.groupBy { it.first.txnId }
            val named = mutableMapOf<Long, String>()
            for ((txnId, rows) in found) {
                val t = dao.get(txnId)?.takeIf { it.counterparty == null } ?: continue
                for ((r, name) in rows) dao.nameRecord(r.id, name)
                val name = bestName(rows)!!
                val next = t.copy(counterparty = name)
                dao.update(next.copy(category = if (t.categoryLocked) t.category else autoCategory(next, dao.records(txnId), overrides, book)))
                named[txnId] = name
            }
            if (named.isNotEmpty()) {
                // A refund or reversal shows the payee of the payment it offsets, as when it was linked.
                for (t in dao.all()) if (t.counterparty == null) named[t.offsetOfId]?.let { dao.update(t.copy(counterparty = it)) }
                invalidateBook()
                recomputeLocked()
            }
            named.size
        }
    }

    // ---- on-device AI ----

    /**
     * Adds a record the on-device model read from skipped message [unparsedId] (after the user tapped Add):
     * normal ingest (duplicates, transfers, tombstones apply), its rawHash marked AI-read, the skipped
     * message dismissed.
     */
    suspend fun addAiRead(record: ParsedRecord, unparsedId: Long?): Outcome {
        val out = ingest(record)
        if (out == Outcome.ADDED || out == Outcome.MERGED || out == Outcome.LINKED || out == Outcome.ASKED) dao.putAiRecord(AiRecordEntity(record.rawHash, clock()))
        if (unparsedId != null) dao.dismissUnparsed(unparsedId)
        return out
    }

    // ---- reconciliation ----

    /** Called with the marks a change cleared ("A later change … clears the mark"), so the UI can say so. */
    @Volatile var onMarksCleared: ((List<ReconciliationEntity>) -> Unit)? = null
    @Volatile private var marksCache: List<ReconciliationEntity>? = null
    private suspend fun marks() = marksCache ?: dao.reconciliations().also { marksCache = it }

    private fun dayOf(ts: Long) = Matcher.dayOf(ts, zone)

    /** Drops every "reconciled through" mark of the accounts of [changed] dated on or after their day. */
    private suspend fun clearMarks(changed: Collection<TxnEntity>, book: AccountBook) {
        val marks = marks()
        if (marks.isEmpty() || changed.isEmpty()) return
        val gone = marks.filter { m ->
            val last4 = book.byKey(m.accountKey)?.last4 ?: m.accountKey.removePrefix("acct:")
            changed.any { t ->
                val l = t.accountLast4 ?: return@any false
                val root = book.rootLast4(l) ?: l
                (Matcher.sameAccount(root, last4) || Matcher.sameAccount(l, last4)) && dayOf(t.timestamp) <= m.throughDay
            }
        }
        if (gone.isEmpty()) return
        gone.forEach { dao.deleteReconciliation(it.accountKey, it.throughDay) }
        marksCache = null
        onMarksCleared?.invoke(gone)
    }

    suspend fun markReconciled(accountKey: String, throughDay: Long, closingPaise: Long?) = lock.withLock {
        dao.putReconciliation(ReconciliationEntity(accountKey, throughDay, closingPaise, clock()))
        marksCache = null
    }

    suspend fun unmarkReconciled(accountKey: String, throughDay: Long) = lock.withLock {
        dao.deleteReconciliation(accountKey, throughDay)
        marksCache = null
    }

    /** Keeps what a statement import read, for its reconciliation report. Returns the import's id. */
    suspend fun addStatementImport(s: StatementImportEntity): Long = lock.withLock { dao.insertStatementImport(s.copy(importedAt = if (s.importedAt == 0L) clock() else s.importedAt)) }

    /**
     * "Accept difference": a manual transaction of [signedPaise] on [last4] at [ts] so the balance chain
     * closes. Never matched or merged; category OTHER (locked), excluded from spending, noted.
     */
    suspend fun addAdjustment(last4: String, signedPaise: Long, ts: Long): Long = lock.withLock {
        require(signedPaise != 0L)
        tx.run {
            val dir = if (signedPaise > 0) Direction.CREDIT else Direction.DEBIT
            val amount = kotlin.math.abs(signedPaise)
            val raw = Reconcile.ADJUSTMENT_NOTE
            val id = dao.insert(TxnEntity(amountPaise = amount, direction = dir, kind = Kind.PAYMENT, channel = Channel.OTHER, timestamp = ts,
                counterparty = Reconcile.ADJUSTMENT_NOTE, category = Category.OTHER, categoryLocked = true, accountLast4 = last4, ref = null,
                timeKnown = true, excluded = true, note = Reconcile.ADJUSTMENT_NOTE))
            dao.insertRecord(RecordEntity(0, id, Source.MANUAL, Reconcile.ADJUSTMENT_SENDER, ts, amount, dir, Kind.PAYMENT, Channel.OTHER, null, last4,
                null, null, "adjust|$last4|$ts|$signedPaise|${clock()}|${System.nanoTime()}".sha256(), raw))
            clearMarks(listOfNotNull(dao.get(id)), loadBook())
            id
        }
    }

    /**
     * "Add manually" for a statement row the parser skipped: stored as that statement's row (same text,
     * the row's date, the statement's account), so it goes through the normal matching and counts in the check.
     */
    suspend fun addStatementRow(fileName: String, last4: String?, day: Long, amountPaise: Long, direction: Direction, line: String,
                                zone: java.time.ZoneId = java.time.ZoneId.systemDefault()): Outcome {
        val ts = java.time.LocalDate.ofEpochDay(day).atTime(StatementImporter.STATEMENT_HOUR, 0).atZone(zone).toInstant().toEpochMilli()
        val text = Reconcile.manualRowText(line)
        val desc = text.split(',').map { it.trim() }.filter { c -> c.any(Char::isLetter) }.maxByOrNull { it.length } ?: text
        val rec = StatementImporter.record(fileName, desc, amountPaise, direction, ts, null, last4, null, text)
        return ingest(rec)
    }

    /** "Move to account…": the transaction and its records now belong to [last4]. */
    suspend fun moveToAccount(txnId: Long, last4: String?): TxnEntity? = lock.withLock {
        tx.run {
            val before = dao.get(txnId) ?: return@run null
            dao.update(before.copy(accountLast4 = last4))
            dao.setRecordsAccount(txnId, last4)
            invalidateBook()
            recomputeLocked()
            clearMarks(listOfNotNull(before, dao.get(txnId)), loadBook())
            before
        }
    }

    /** "Mark as failed / reversed": no money moved, so it's left out of balances and spending. Returns the row as it was. */
    suspend fun markFailed(txnId: Long): TxnEntity? = lock.withLock {
        tx.run {
            val before = dao.get(txnId) ?: return@run null
            dao.update(before.copy(kind = Kind.FAILED, excluded = true))
            clearMarks(listOf(before), loadBook())
            before
        }
    }

    /** Undo for [markFailed]. */
    suspend fun restoreKind(prev: TxnEntity) = lock.withLock {
        tx.run {
            val cur = dao.get(prev.id) ?: return@run
            dao.update(cur.copy(kind = prev.kind, excluded = prev.excluded))
            clearMarks(listOf(cur), loadBook())
        }
    }

    suspend fun setBudget(category: Category?, paise: Long?) {
        val key = category?.name ?: "ALL"
        if (paise == null || paise <= 0) dao.deleteBudget(key) else dao.putBudget(BudgetEntity(key, paise))
    }

    companion object {
        /**
         * A live SMS is stamped with its receive time, the inbox copy with the SMS app's time;
         * the two can differ a little. Besides the exact hash, a deleted SMS is remembered by
         * sender + text + 15-minute slot; checking the slot either side blocks the same text
         * at least 15 and at most 30 minutes away ([Matcher]'s redelivery window is 30).
         */
        private fun smsAlias(sender: String, raw: String, slot: Long) = "sms~" + "${sender.trim().uppercase()}|$slot|${raw.trim()}".sha256()
        private fun slot(ts: Long) = ts / (Matcher.NEAR_DUP_WINDOW_MS / 2)

        /** Tombstones written for a deleted record. */
        fun tombstonesOf(r: RecordEntity): List<String> =
            if (r.source == Source.SMS) listOf(r.rawHash, smsAlias(r.sender, r.raw, slot(r.timestamp))) else listOf(r.rawHash)

        /** Tombstones that block a new record: its hash, and for an SMS the neighbouring slots too. */
        fun tombstoneChecks(r: ParsedRecord): List<String> =
            if (r.source != Source.SMS) listOf(r.rawHash)
            else listOf(r.rawHash) + (-1L..1L).map { smsAlias(r.sender, r.raw, slot(r.timestamp) + it) }
    }
}
