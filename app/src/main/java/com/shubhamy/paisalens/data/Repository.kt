package com.shubhamy.paisalens.data

import androidx.room.withTransaction
import com.shubhamy.paisalens.core.*
import com.shubhamy.paisalens.core.Matcher.Decision
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Runs a block in one database transaction (Room's withTransaction; a plain call in JVM tests). */
interface TxRunner { suspend fun <R> run(block: suspend () -> R): R }

/** All writes go through here so the matcher always sees a consistent database. */
class Repository(val dao: TxnDao, private val tx: TxRunner, private val clock: () -> Long = System::currentTimeMillis) {
    constructor(db: AppDatabase) : this(db.txns(), object : TxRunner {
        override suspend fun <R> run(block: suspend () -> R): R = db.withTransaction { block() }
    })

    private val lock = Mutex()

    /** [DELETED]: the user deleted this record before (tombstone), so it is not added again. */
    enum class Outcome { ADDED, MERGED, LINKED, ASKED, DUPLICATE, DELETED }

    suspend fun ingest(record: ParsedRecord): Outcome = lock.withLock {
        tx.run { ingestLocked(record) }
    }

    suspend fun ingestAll(records: List<ParsedRecord>): Map<Outcome, Int> = lock.withLock {
        val counts = mutableMapOf<Outcome, Int>()
        // Oldest first so live records (SMS) come before later statement rows of the same day.
        for (chunk in records.sortedBy { it.timestamp }.chunked(200)) {
            tx.run { for (r in chunk) counts.merge(ingestLocked(r), 1, Int::plus) }
        }
        counts
    }

    /** Every ingestion path (SMS, notifications, email, statements, mbox, shared text) ends here. */
    private suspend fun ingestLocked(record: ParsedRecord): Outcome {
        if (dao.anyDeleted(tombstoneChecks(record))) return Outcome.DELETED
        if (dao.hashExists(record.rawHash)) return Outcome.DUPLICATE
        // A copy of a deleted payment from another source (statement row, email receipt).
        val (lo, hi) = DeletedPayments.range(record.amountPaise)
        val ghosts = dao.deletedKeysBetween(lo, hi).mapIndexedNotNull { i, k -> DeletedPayments.decode(k, -(i + 1L)) }
        if (DeletedPayments.matches(record, ghosts)) return Outcome.DELETED
        val window = 2 * 86_400_000L
        val near = dao.near(record.amountPaise, record.timestamp - window, record.timestamp + window)
        val byRef = record.ref?.let { dao.withRef(Matcher.normRef(it)) }.orEmpty()
        val txns = (near + byRef).distinctBy { it.id }
        val records = if (txns.isEmpty()) emptyMap() else dao.recordsFor(txns.map { it.id }).groupBy { it.txnId }
        val candidates = txns.map { t ->
            Matcher.Candidate(t.id, t.amountPaise, t.direction, t.kind, t.timestamp, records[t.id].orEmpty().map { it.toParsed() })
        }
        val overrides = overrideMap()
        return when (val d = Matcher.decide(record, candidates)) {
            Decision.Duplicate -> Outcome.DUPLICATE
            Decision.New -> { newTxn(record, overrides); Outcome.ADDED }
            is Decision.Merge -> {
                dao.insertRecord(RecordEntity.from(d.txnId, record))
                refresh(d.txnId, overrides)
                Outcome.MERGED
            }
            is Decision.Link -> {
                val id = newTxn(record, overrides)
                val other = dao.get(d.txnId)!!
                val mine = dao.get(id)!!
                when (d.type) {
                    Matcher.LinkType.TRANSFER -> {
                        dao.update(mine.copy(transferPeerId = other.id, category = if (mine.categoryLocked) mine.category else Category.TRANSFER))
                        dao.update(other.copy(transferPeerId = id, category = if (other.categoryLocked) other.category else Category.TRANSFER))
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
                val id = newTxn(record, overrides)
                dao.insertReview(ReviewEntity(txnId = id, otherTxnId = d.txnId, asTransfer = d.asTransfer, score = d.score))
                Outcome.ASKED
            }
        }
    }

    private suspend fun newTxn(r: ParsedRecord, overrides: Map<String, Category>): Long {
        val id = dao.insert(
            TxnEntity(
                amountPaise = r.amountPaise, direction = r.direction, kind = r.kind, channel = r.channel, timestamp = r.timestamp,
                counterparty = r.counterparty, category = Categorizer.categorize(r.counterparty, r.direction, r.kind, overrides = overrides),
                accountLast4 = r.accountLast4, ref = r.ref?.let(Matcher::normRef), timeKnown = r.source != Source.STATEMENT,
            )
        )
        dao.insertRecord(RecordEntity.from(id, r))
        return id
    }

    /** Recompute a transaction's best fields from all its records. */
    private suspend fun refresh(txnId: Long, overrides: Map<String, Category>) {
        val t = dao.get(txnId) ?: return
        val recs = dao.records(txnId)
        if (recs.isEmpty()) { dao.delete(txnId); return }
        val live = recs.filter { it.source != Source.STATEMENT }
        val name = recs.mapNotNull { r -> r.counterparty?.let { it to nameRank(r.source, it) } }.maxByOrNull { it.second }?.first
        val kind = recs.map { it.kind }.firstOrNull { it != Kind.PAYMENT } ?: Kind.PAYMENT
        val channel = recs.map { it.channel }.firstOrNull { it != Channel.OTHER } ?: Channel.OTHER
        val isTransfer = t.transferPeerId != null
        dao.update(
            t.copy(
                timestamp = (live.minByOrNull { it.timestamp } ?: recs.first()).timestamp,
                timeKnown = live.isNotEmpty(),
                counterparty = name,
                kind = kind,
                channel = channel,
                accountLast4 = recs.firstNotNullOfOrNull { it.accountLast4 },
                ref = recs.firstNotNullOfOrNull { it.ref },
                category = if (t.categoryLocked) t.category else Categorizer.categorize(name, t.direction, kind, isTransfer, overrides),
            )
        )
    }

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
                val key = Similarity.key(name)
                dao.putOverride(CategoryOverrideEntity(key, category))
                for (other in dao.all()) {
                    if (other.id != txnId && !other.categoryLocked && other.counterparty != null && Similarity.key(other.counterparty) == key &&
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
            val p = r.toParsed()
            val id = dao.insert(
                TxnEntity(amountPaise = p.amountPaise, direction = p.direction, kind = p.kind, channel = p.channel, timestamp = p.timestamp,
                    counterparty = p.counterparty, category = Categorizer.categorize(p.counterparty, p.direction, p.kind, overrides = o),
                    accountLast4 = p.accountLast4, ref = p.ref, timeKnown = p.source != Source.STATEMENT)
            )
            dao.moveRecord(recordId, id)
            refresh(oldTxn, o)
        }
    }

    suspend fun resolveReview(review: ReviewEntity, accept: Boolean) = lock.withLock {
        tx.run {
            if (accept) {
                val a = dao.get(review.otherTxnId); val b = dao.get(review.txnId)
                if (a != null && b != null) {
                    if (review.asTransfer) {
                        dao.update(a.copy(transferPeerId = b.id, category = Category.TRANSFER))
                        dao.update(b.copy(transferPeerId = a.id, category = Category.TRANSFER))
                    } else {
                        dao.moveRecords(b.id, a.id)
                        dao.delete(b.id)
                        dao.resolveReviewsFor(b.id)
                        refresh(a.id, overrideMap())
                    }
                }
            }
            dao.resolveReview(review.id)
        }
    }

    // ---- deleting transactions ----

    /** What [delete] removed, so [undoDelete] can put it back exactly. */
    data class Deleted(
        val txns: List<TxnEntity>,
        val records: List<RecordEntity>,
        /** Other transactions that pointed at a deleted one (transfer peer / refund), as they were. */
        val linked: List<TxnEntity>,
        val reviews: List<ReviewEntity>,
        val tombstones: List<String>,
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
            dao.deleteRecordsOf(idList)
            dao.deleteTxns(idList)
            val o = overrideMap()
            for (l in linked) {
                val peerGone = l.transferPeerId in idSet
                dao.setLinks(l.id, l.transferPeerId.takeUnless { it in idSet }, l.offsetOfId.takeUnless { it in idSet })
                // No longer a transfer: categorise it again (unless the user picked the category).
                if (peerGone) refresh(l.id, o)
            }
            Deleted(txns, records, linked, reviews, tombstones)
        }
    }

    /** Puts back what [delete] removed (same ids, records, category, note, links) and lifts the tombstones. */
    suspend fun undoDelete(d: Deleted) = lock.withLock {
        tx.run {
            dao.removeDeletedHashes(d.tombstones)
            dao.insertTxns(d.txns)
            d.records.forEach { dao.insertRecord(it) }
            for (l in d.linked) {
                val cur = dao.get(l.id) ?: continue
                dao.update(cur.copy(transferPeerId = l.transferPeerId, offsetOfId = l.offsetOfId,
                    category = if (cur.categoryLocked) cur.category else l.category))
            }
            if (d.reviews.isNotEmpty()) dao.insertReviews(d.reviews)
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

    suspend fun addUnparsed(sender: String, ts: Long, body: String) {
        dao.insertUnparsed(UnparsedEntity(sender = sender, timestamp = ts, body = body, rawHash = rawHashOf(Source.SMS, sender, ts, body)))
    }

    /** Stores a credit-card statement or limit; the same SMS twice is ignored (rawHash). */
    suspend fun addCardEvent(event: CardEvent, sender: String, body: String): Boolean =
        dao.insertCardEvent(CardEventEntity.from(event, rawHashOf(Source.SMS, sender.trim().uppercase(), event.timestamp, body))) != -1L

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
