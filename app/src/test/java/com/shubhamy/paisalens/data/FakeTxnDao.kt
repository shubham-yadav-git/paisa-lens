package com.shubhamy.paisalens.data

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

/** In-memory [TxnDao] with the same semantics as the Room queries, so [Repository] runs on the JVM. */
class FakeTxnDao : TxnDao {
    val txns = sortedMapOf<Long, TxnEntity>()
    val recs = sortedMapOf<Long, RecordEntity>()
    val reviews = sortedMapOf<Long, ReviewEntity>()
    val overridesMap = mutableMapOf<String, CategoryOverrideEntity>()
    val budgetsMap = mutableMapOf<String, BudgetEntity>()
    val unparsedRows = mutableListOf<UnparsedEntity>()
    val cardRows = mutableListOf<CardEventEntity>()
    val tombstones = mutableMapOf<String, DeletedHashEntity>()
    val dismissalRows = mutableMapOf<String, DismissalEntity>()
    val accountRows = mutableMapOf<String, AccountEntity>()
    val selfIdRows = mutableMapOf<String, SelfIdEntity>()
    val reconRows = mutableMapOf<Pair<String, Long>, ReconciliationEntity>()
    val importRows = sortedMapOf<Long, StatementImportEntity>()
    private var importSeq = 0L
    val aiRows = mutableMapOf<String, AiRecordEntity>()
    val dismissedUnparsed = mutableSetOf<Long>()
    // AUTOINCREMENT: ids are never reused.
    private var txnSeq = 0L; private var recSeq = 0L; private var reviewSeq = 0L

    override fun observeAll(): Flow<List<TxnEntity>> = flowOf(txns.values.sortedByDescending { it.timestamp })
    override suspend fun all() = txns.values.sortedByDescending { it.timestamp }
    override suspend fun get(id: Long) = txns[id]
    override fun observe(id: Long): Flow<TxnEntity?> = flowOf(txns[id])
    override suspend fun near(amount: Long, from: Long, to: Long) = txns.values.filter { it.amountPaise == amount && it.timestamp in from..to }
    override suspend fun withRef(ref: String) = recs.values.filter { it.ref == ref }.mapNotNull { txns[it.txnId] }
    override suspend fun insert(t: TxnEntity): Long {
        val id = if (t.id == 0L) ++txnSeq else t.id.also { txnSeq = maxOf(txnSeq, it) }
        require(id !in txns) { "txn $id exists" }
        txns[id] = t.copy(id = id); return id
    }
    override suspend fun update(t: TxnEntity) { if (t.id in txns) txns[t.id] = t }
    override suspend fun delete(id: Long) { txns.remove(id) }
    override suspend fun records(txnId: Long) = recs.values.filter { it.txnId == txnId }.sortedBy { it.timestamp }
    override fun observeRecords(txnId: Long): Flow<List<RecordEntity>> = flowOf(recs.values.filter { it.txnId == txnId })
    override suspend fun recordsFor(ids: List<Long>) = recs.values.filter { it.txnId in ids }
    override suspend fun hashExists(hash: String) = recs.values.any { it.rawHash == hash }
    override suspend fun insertRecord(r: RecordEntity): Long {
        if (recs.values.any { it.rawHash == r.rawHash } || r.id in recs) return -1
        val id = if (r.id == 0L) ++recSeq else r.id.also { recSeq = maxOf(recSeq, it) }
        recs[id] = r.copy(id = id); return id
    }
    override suspend fun moveRecords(from: Long, to: Long) { recs.replaceAll { _, r -> if (r.txnId == from) r.copy(txnId = to) else r } }
    override suspend fun moveRecord(recordId: Long, to: Long) { recs[recordId]?.let { recs[recordId] = it.copy(txnId = to) } }
    override suspend fun record(id: Long) = recs[id]
    override fun recordCount(): Flow<Int> = flowOf(recs.size)
    override fun countsBySource(): Flow<List<SourceCount>> = flowOf(emptyList())
    override suspend fun insertReview(r: ReviewEntity): Long { val id = ++reviewSeq; reviews[id] = r.copy(id = id); return id }
    override fun openReviews(): Flow<List<ReviewEntity>> = flowOf(reviews.values.filter { !it.resolved })
    override suspend fun resolveReview(id: Long) { reviews[id]?.let { reviews[id] = it.copy(resolved = true) } }
    override suspend fun resolveReviewsFor(txnId: Long) { reviews.replaceAll { _, r -> if (r.txnId == txnId || r.otherTxnId == txnId) r.copy(resolved = true) else r } }
    override suspend fun putOverride(o: CategoryOverrideEntity) { overridesMap[o.merchantKey] = o }
    override suspend fun overrides() = overridesMap.values.toList()
    override suspend fun putBudget(b: BudgetEntity) { budgetsMap[b.key] = b }
    override suspend fun deleteBudget(key: String) { budgetsMap.remove(key) }
    override fun observeBudgets(): Flow<List<BudgetEntity>> = flowOf(budgetsMap.values.toList())
    override suspend fun budgets() = budgetsMap.values.toList()
    override suspend fun knownSmsTexts() = recs.values.filter { it.source == com.shubhamy.paisalens.core.Source.SMS }.map { it.raw } + unparsedRows.map { it.body }
    override suspend fun insertUnparsed(u: UnparsedEntity): Long { unparsedRows += u; return unparsedRows.size.toLong() }
    override fun observeUnparsed(): Flow<List<UnparsedEntity>> = flowOf(unparsedRows)
    override suspend fun dismissUnparsed(id: Long) { dismissedUnparsed += id }
    override suspend fun insertCardEvent(e: CardEventEntity): Long { if (cardRows.any { it.rawHash == e.rawHash }) return -1; cardRows += e; return cardRows.size.toLong() }
    override fun observeCardEvents(): Flow<List<CardEventEntity>> = flowOf(cardRows)
    override suspend fun cardEvents() = cardRows.toList()
    private fun balance() = recs.values.filter { it.accountLast4 != null && (it.balancePaise != null || it.source == com.shubhamy.paisalens.core.Source.SMS) }
        .sortedWith(compareBy({ it.timestamp }, { it.id })).map { BalanceRow(it.source, it.sender, it.accountLast4, it.balancePaise, it.timestamp) }
    override fun observeBalanceRows(): Flow<List<BalanceRow>> = flowOf(balance())
    override suspend fun balanceRows() = balance()

    override suspend fun getAll(ids: List<Long>) = ids.mapNotNull { txns[it] }
    override suspend fun linkedTo(ids: List<Long>) = txns.values.filter { it.transferPeerId in ids || it.offsetOfId in ids }
    override suspend fun reviewsFor(ids: List<Long>) = reviews.values.filter { it.txnId in ids || it.otherTxnId in ids }
    override suspend fun deleteReviews(ids: List<Long>) { ids.forEach { reviews.remove(it) } }
    override suspend fun deleteRecordsOf(txnIds: List<Long>) { recs.values.removeIf { it.txnId in txnIds } }
    override suspend fun deleteTxns(ids: List<Long>) { ids.forEach { txns.remove(it) } }
    override suspend fun setLinks(id: Long, peer: Long?, offset: Long?) { txns[id]?.let { txns[id] = it.copy(transferPeerId = peer, offsetOfId = offset) } }
    override suspend fun insertTxns(t: List<TxnEntity>) { t.forEach { txns[it.id] = it; txnSeq = maxOf(txnSeq, it.id) } }
    override suspend fun insertReviews(r: List<ReviewEntity>) { r.forEach { reviews[it.id] = it } }
    override suspend fun putDeletedHashes(h: List<DeletedHashEntity>) { h.forEach { tombstones[it.rawHash] = it } }
    override suspend fun anyDeleted(hashes: List<String>) = hashes.any { it in tombstones }
    override suspend fun removeDeletedHashes(hashes: List<String>) { hashes.forEach { tombstones.remove(it) } }
    override suspend fun deletedHashes() = tombstones.values.toList()
    override suspend fun deletedKeysBetween(lo: String, hi: String) = tombstones.keys.filter { it >= lo && it < hi }
    override suspend fun putDismissal(d: DismissalEntity) { dismissalRows[d.key] = d }
    override suspend fun deleteDismissal(key: String) { dismissalRows.remove(key) }
    override suspend fun dismissal(key: String) = dismissalRows[key]
    override fun observeDismissals(): Flow<List<DismissalEntity>> = flowOf(dismissalRows.values.toList())
    override suspend fun dismissals() = dismissalRows.values.toList()
    override fun observeAccounts(): Flow<List<AccountEntity>> = flowOf(accountRows.values.toList())
    override suspend fun accounts() = accountRows.values.toList()
    override suspend fun putAccount(a: AccountEntity) { accountRows[a.key] = a }
    override suspend fun deleteAccount(key: String) { accountRows.remove(key) }
    override fun observeSelfIds(): Flow<List<SelfIdEntity>> = flowOf(selfIdRows.values.sortedBy { it.createdAt })
    override suspend fun selfIds() = selfIdRows.values.sortedBy { it.createdAt }
    override suspend fun putSelfId(s: SelfIdEntity) { selfIdRows[s.value] = s }
    override suspend fun deleteSelfId(value: String) { selfIdRows.remove(value) }
    private fun usage() = recs.values.filter { it.accountLast4 != null }.groupBy { Triple(it.accountLast4!!, it.sender, it.source) }.map { (k, l) ->
        AccountUsageRow(k.first, k.second, k.third, l.size, l.maxOf { it.timestamp },
            l.count { it.raw.lowercase().let { r -> "debit card" in r || "card used" in r } }, l.count { "credit card" in it.raw.lowercase() })
    }
    override fun observeAccountUsage(): Flow<List<AccountUsageRow>> = flowOf(usage())
    override suspend fun accountUsage() = usage()
    private fun counts() = txns.values.filter { it.accountLast4 != null }.groupBy { it.accountLast4!! }.map { (k, l) -> AccountTxnCount(k, l.size, l.maxOf { it.timestamp }) }
    override suspend fun accountTxnCounts() = counts()
    override fun observeAccountTxnCounts(): Flow<List<AccountTxnCount>> = flowOf(counts())
    override suspend fun nameRecord(id: Long, name: String) { recs[id]?.let { if (it.counterparty == null) recs[id] = it.copy(counterparty = name) } }
    override suspend fun allRecordsSlim() = recs.values.map { RecordSlim(it.txnId, it.source, it.accountLast4, it.counterparty, it.ref, it.raw) }
    override suspend fun allReviews() = reviews.values.toList()
    private fun cardBills() = recs.values.mapNotNull { r ->
        val t = txns[r.txnId] ?: return@mapNotNull null
        if (t.direction != com.shubhamy.paisalens.core.Direction.DEBIT || (t.category != com.shubhamy.paisalens.core.Category.CARD_BILL && t.kind != com.shubhamy.paisalens.core.Kind.BILL_PAYMENT)) null
        else CardBillRaw(t.id, t.accountLast4, t.transferPeerId?.let { txns[it]?.accountLast4 }, r.raw, r.counterparty)
    }
    override fun observeCardBillRaws(): Flow<List<CardBillRaw>> = flowOf(cardBills())
    override suspend fun cardBillRaws() = cardBills()
    override suspend fun txnCount() = txns.size
    override suspend fun putReconciliation(r: ReconciliationEntity) { reconRows[r.accountKey to r.throughDay] = r }
    override suspend fun reconciliations() = reconRows.values.toList()
    override fun observeReconciliations(): Flow<List<ReconciliationEntity>> = flowOf(reconRows.values.toList())
    override suspend fun deleteReconciliation(key: String, day: Long) { reconRows.remove(key to day) }
    override suspend fun insertStatementImport(s: StatementImportEntity): Long { val id = ++importSeq; importRows[id] = s.copy(id = id); return id }
    override suspend fun putStatementImport(s: StatementImportEntity) { importRows[s.id] = s; importSeq = maxOf(importSeq, s.id) }
    override suspend fun statementImports() = importRows.values.sortedWith(compareByDescending<StatementImportEntity> { it.importedAt }.thenByDescending { it.id })
    override fun observeStatementImports(): Flow<List<StatementImportEntity>> = flowOf(importRows.values.toList())
    override fun observeTxnsBetween(from: Long, to: Long): Flow<List<TxnEntity>> = flowOf(txns.values.filter { it.timestamp in from..to })
    override fun observeRecordsBetween(from: Long, to: Long): Flow<List<RecordEntity>> = flowOf(recs.values.filter { it.timestamp in from..to })
    override suspend fun setRecordsAccount(txnId: Long, last4: String?) { recs.replaceAll { _, r -> if (r.txnId == txnId) r.copy(accountLast4 = last4) else r } }
    override suspend fun putAiRecord(a: AiRecordEntity) { aiRows[a.rawHash] = a }
    override suspend fun aiRecords() = aiRows.values.toList()
    override fun observeAiHashes(): Flow<List<String>> = flowOf(aiRows.keys.toList())
    override fun observeAiTxnIds(): Flow<List<Long>> = flowOf(recs.values.filter { it.rawHash in aiRows }.map { it.txnId }.distinct())
    override suspend fun unparsed(id: Long) = unparsedRows.getOrNull(id.toInt() - 1)
    val pairRows = mutableMapOf<Pair<String, String>, MerchantAliasEntity>()
    override suspend fun putMerchantPair(p: MerchantAliasEntity) { pairRows[p.a to p.b] = p }
    override suspend fun merchantPairs() = pairRows.values.sortedWith(compareBy({ it.a }, { it.b }))
    override suspend fun deleteMerchantPair(a: String, b: String) { pairRows.remove(a to b) }
    val reasonRows = sortedMapOf<String, MergeReasonEntity>()
    override suspend fun putMergeReason(r: MergeReasonEntity) { reasonRows[r.rawHash] = r }
    override suspend fun mergeReasons() = reasonRows.values.toList()
    override fun observeMergeReasons(): Flow<List<MergeReasonEntity>> = flowOf(reasonRows.values.toList())
    override suspend fun deleteMergeReason(hash: String) { reasonRows.remove(hash) }
    override suspend fun allRecords() = recs.values.sortedWith(compareBy({ it.timestamp }, { it.id }))
    override suspend fun txnsBetween(from: Long, to: Long) = txns.values.filter { it.timestamp in from..to }
    private fun timed() = recs.values.filter { it.balancePaise != null && it.source != com.shubhamy.paisalens.core.Source.STATEMENT }
    override suspend fun balanceAccounts() = timed().mapNotNull { it.accountLast4?.takeIf(String::isNotEmpty) }.distinct()
    override suspend fun balanceBefore(accounts: List<String>, notTxn: Long, before: Long) =
        timed().filter { it.accountLast4 in accounts && it.txnId != notTxn && it.timestamp < before }.maxWithOrNull(compareBy({ it.timestamp }, { it.id }))
    override suspend fun balanceAfter(accounts: List<String>, notTxn: Long, after: Long) =
        timed().filter { it.accountLast4 in accounts && it.txnId != notTxn && it.timestamp > after }.minWithOrNull(compareBy({ it.timestamp }, { it.id }))
    override suspend fun pruneDismissals(today: Long) { dismissalRows.values.removeIf { it.untilEpochDay != null && it.untilEpochDay < today } }
}

object DirectTx : TxRunner { override suspend fun <R> run(block: suspend () -> R): R = block() }
