package com.shubhamy.paisalens.data

import android.content.Context
import androidx.room.*
import com.shubhamy.paisalens.core.*
import com.shubhamy.paisalens.security.DbKey
import kotlinx.coroutines.flow.Flow
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory

class Converters {
    @TypeConverter fun dir(v: Direction) = v.name
    @TypeConverter fun dir(v: String) = Direction.valueOf(v)
    @TypeConverter fun kind(v: Kind) = v.name
    @TypeConverter fun kind(v: String) = Kind.valueOf(v)
    @TypeConverter fun ch(v: Channel) = v.name
    @TypeConverter fun ch(v: String) = Channel.valueOf(v)
    @TypeConverter fun src(v: Source) = v.name
    @TypeConverter fun src(v: String) = Source.valueOf(v)
    @TypeConverter fun cat(v: Category) = v.name
    @TypeConverter fun cat(v: String) = runCatching { Category.valueOf(v) }.getOrDefault(Category.OTHER)
    @TypeConverter fun cardType(v: CardEventType) = v.name
    @TypeConverter fun cardType(v: String) = CardEventType.valueOf(v)
}

@Dao
interface TxnDao {
    @Query("SELECT * FROM txn ORDER BY timestamp DESC")
    fun observeAll(): Flow<List<TxnEntity>>

    @Query("SELECT * FROM txn ORDER BY timestamp DESC")
    suspend fun all(): List<TxnEntity>

    @Query("SELECT * FROM txn WHERE id = :id")
    suspend fun get(id: Long): TxnEntity?

    @Query("SELECT * FROM txn WHERE id = :id")
    fun observe(id: Long): Flow<TxnEntity?>

    /** Possible matches for a new record: same amount, near in time. */
    @Query("SELECT * FROM txn WHERE amountPaise = :amount AND timestamp BETWEEN :from AND :to")
    suspend fun near(amount: Long, from: Long, to: Long): List<TxnEntity>

    @Query("SELECT t.* FROM txn t JOIN record r ON r.txnId = t.id WHERE r.ref = :ref")
    suspend fun withRef(ref: String): List<TxnEntity>

    @Insert suspend fun insert(t: TxnEntity): Long
    @Update suspend fun update(t: TxnEntity)
    @Query("DELETE FROM txn WHERE id = :id") suspend fun delete(id: Long)

    @Query("SELECT * FROM record WHERE txnId = :txnId ORDER BY timestamp")
    suspend fun records(txnId: Long): List<RecordEntity>

    @Query("SELECT * FROM record WHERE txnId = :txnId ORDER BY timestamp")
    fun observeRecords(txnId: Long): Flow<List<RecordEntity>>

    @Query("SELECT * FROM record WHERE txnId IN (:ids)")
    suspend fun recordsFor(ids: List<Long>): List<RecordEntity>

    @Query("SELECT EXISTS(SELECT 1 FROM record WHERE rawHash = :hash)")
    suspend fun hashExists(hash: String): Boolean

    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun insertRecord(r: RecordEntity): Long
    @Query("UPDATE record SET txnId = :to WHERE txnId = :from") suspend fun moveRecords(from: Long, to: Long)
    @Query("UPDATE record SET txnId = :to WHERE id = :recordId") suspend fun moveRecord(recordId: Long, to: Long)
    @Query("SELECT * FROM record WHERE id = :id") suspend fun record(id: Long): RecordEntity?

    @Query("SELECT COUNT(*) FROM record") fun recordCount(): Flow<Int>
    @Query("SELECT source, COUNT(*) AS n FROM record GROUP BY source") fun countsBySource(): Flow<List<SourceCount>>

    // reviews
    @Insert suspend fun insertReview(r: ReviewEntity): Long
    @Query("SELECT * FROM review WHERE resolved = 0 ORDER BY id DESC") fun openReviews(): Flow<List<ReviewEntity>>
    @Query("UPDATE review SET resolved = 1 WHERE id = :id") suspend fun resolveReview(id: Long)
    @Query("UPDATE review SET resolved = 1 WHERE txnId = :txnId OR otherTxnId = :txnId") suspend fun resolveReviewsFor(txnId: Long)

    // overrides
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putOverride(o: CategoryOverrideEntity)
    @Query("SELECT * FROM category_override") suspend fun overrides(): List<CategoryOverrideEntity>

    // budgets
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putBudget(b: BudgetEntity)
    @Query("DELETE FROM budget WHERE `key` = :key") suspend fun deleteBudget(key: String)
    @Query("SELECT * FROM budget") fun observeBudgets(): Flow<List<BudgetEntity>>
    @Query("SELECT * FROM budget") suspend fun budgets(): List<BudgetEntity>

    // unparsed
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun insertUnparsed(u: UnparsedEntity): Long
    @Query("SELECT * FROM unparsed WHERE dismissed = 0 ORDER BY timestamp DESC LIMIT 200") fun observeUnparsed(): Flow<List<UnparsedEntity>>
    @Query("UPDATE unparsed SET dismissed = 1 WHERE id = :id") suspend fun dismissUnparsed(id: Long)

    // credit cards
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun insertCardEvent(e: CardEventEntity): Long
    @Query("SELECT * FROM card_events ORDER BY timestamp") fun observeCardEvents(): Flow<List<CardEventEntity>>
    @Query("SELECT * FROM card_events ORDER BY timestamp") suspend fun cardEvents(): List<CardEventEntity>

    // balances: every record that names an account (the newest with a balance wins, see Balances)
    @Query("SELECT source, sender, accountLast4, balancePaise, timestamp FROM record WHERE accountLast4 IS NOT NULL AND (balancePaise IS NOT NULL OR source = 'SMS') ORDER BY timestamp, id")
    fun observeBalanceRows(): Flow<List<BalanceRow>>
    @Query("SELECT source, sender, accountLast4, balancePaise, timestamp FROM record WHERE accountLast4 IS NOT NULL AND (balancePaise IS NOT NULL OR source = 'SMS') ORDER BY timestamp, id")
    suspend fun balanceRows(): List<BalanceRow>

    // deleting transactions
    @Query("SELECT * FROM txn WHERE id IN (:ids)") suspend fun getAll(ids: List<Long>): List<TxnEntity>
    @Query("SELECT * FROM txn WHERE transferPeerId IN (:ids) OR offsetOfId IN (:ids)") suspend fun linkedTo(ids: List<Long>): List<TxnEntity>
    @Query("SELECT * FROM review WHERE txnId IN (:ids) OR otherTxnId IN (:ids)") suspend fun reviewsFor(ids: List<Long>): List<ReviewEntity>
    @Query("DELETE FROM review WHERE id IN (:ids)") suspend fun deleteReviews(ids: List<Long>)
    @Query("DELETE FROM record WHERE txnId IN (:txnIds)") suspend fun deleteRecordsOf(txnIds: List<Long>)
    @Query("DELETE FROM txn WHERE id IN (:ids)") suspend fun deleteTxns(ids: List<Long>)
    @Query("UPDATE txn SET transferPeerId = :peer, offsetOfId = :offset WHERE id = :id") suspend fun setLinks(id: Long, peer: Long?, offset: Long?)
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun insertTxns(t: List<TxnEntity>)
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun insertReviews(r: List<ReviewEntity>)

    // tombstones
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putDeletedHashes(h: List<DeletedHashEntity>)
    @Query("SELECT EXISTS(SELECT 1 FROM deleted_hashes WHERE rawHash IN (:hashes))") suspend fun anyDeleted(hashes: List<String>): Boolean
    @Query("DELETE FROM deleted_hashes WHERE rawHash IN (:hashes)") suspend fun removeDeletedHashes(hashes: List<String>)
    @Query("SELECT * FROM deleted_hashes") suspend fun deletedHashes(): List<DeletedHashEntity>
    @Query("SELECT rawHash FROM deleted_hashes WHERE rawHash >= :lo AND rawHash < :hi") suspend fun deletedKeysBetween(lo: String, hi: String): List<String>

    // dismissals
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putDismissal(d: DismissalEntity)
    @Query("DELETE FROM dismissals WHERE `key` = :key") suspend fun deleteDismissal(key: String)
    @Query("SELECT * FROM dismissals WHERE `key` = :key") suspend fun dismissal(key: String): DismissalEntity?
    @Query("SELECT * FROM dismissals") fun observeDismissals(): Flow<List<DismissalEntity>>
    @Query("SELECT * FROM dismissals") suspend fun dismissals(): List<DismissalEntity>
    // accounts and self ids
    @Query("SELECT * FROM accounts") fun observeAccounts(): Flow<List<AccountEntity>>
    @Query("SELECT * FROM accounts") suspend fun accounts(): List<AccountEntity>
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putAccount(a: AccountEntity)
    @Query("DELETE FROM accounts WHERE `key` = :key") suspend fun deleteAccount(key: String)
    @Query("SELECT * FROM self_ids ORDER BY createdAt") fun observeSelfIds(): Flow<List<SelfIdEntity>>
    @Query("SELECT * FROM self_ids ORDER BY createdAt") suspend fun selfIds(): List<SelfIdEntity>
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putSelfId(s: SelfIdEntity)
    @Query("DELETE FROM self_ids WHERE value = :value") suspend fun deleteSelfId(value: String)
    @Query("SELECT accountLast4 AS last4, sender, source, COUNT(*) AS n, MAX(timestamp) AS lastSeen, " +
        "SUM(CASE WHEN lower(raw) LIKE '%debit card%' OR lower(raw) LIKE '%card used%' THEN 1 ELSE 0 END) AS debitCardHits, " +
        "SUM(CASE WHEN lower(raw) LIKE '%credit card%' THEN 1 ELSE 0 END) AS creditCardHits " +
        "FROM record WHERE accountLast4 IS NOT NULL GROUP BY accountLast4, sender, source")
    fun observeAccountUsage(): Flow<List<AccountUsageRow>>
    @Query("SELECT accountLast4 AS last4, sender, source, COUNT(*) AS n, MAX(timestamp) AS lastSeen, " +
        "SUM(CASE WHEN lower(raw) LIKE '%debit card%' OR lower(raw) LIKE '%card used%' THEN 1 ELSE 0 END) AS debitCardHits, " +
        "SUM(CASE WHEN lower(raw) LIKE '%credit card%' THEN 1 ELSE 0 END) AS creditCardHits " +
        "FROM record WHERE accountLast4 IS NOT NULL GROUP BY accountLast4, sender, source")
    suspend fun accountUsage(): List<AccountUsageRow>
    @Query("SELECT accountLast4 AS last4, COUNT(*) AS n, MAX(timestamp) AS lastSeen FROM txn WHERE accountLast4 IS NOT NULL GROUP BY accountLast4")
    suspend fun accountTxnCounts(): List<AccountTxnCount>
    @Query("SELECT accountLast4 AS last4, COUNT(*) AS n, MAX(timestamp) AS lastSeen FROM txn WHERE accountLast4 IS NOT NULL GROUP BY accountLast4")
    fun observeAccountTxnCounts(): Flow<List<AccountTxnCount>>
    @Query("UPDATE record SET counterparty = :name WHERE id = :id AND counterparty IS NULL") suspend fun nameRecord(id: Long, name: String)
    /** Every record, slim (no IN list: thousands of ids would pass SQLite's bind limit). */
    @Query("SELECT txnId, source, accountLast4, counterparty, ref, raw FROM record") suspend fun allRecordsSlim(): List<RecordSlim>
    @Query("SELECT * FROM review") suspend fun allReviews(): List<ReviewEntity>
    @Query("SELECT r.txnId AS txnId, t.accountLast4 AS accountLast4, p.accountLast4 AS peerLast4, r.raw AS raw, r.counterparty AS counterparty FROM record r JOIN txn t ON t.id = r.txnId " +
        "LEFT JOIN txn p ON p.id = t.transferPeerId WHERE t.direction = 'DEBIT' AND (t.category = 'CARD_BILL' OR t.kind = 'BILL_PAYMENT')")
    fun observeCardBillRaws(): Flow<List<CardBillRaw>>
    @Query("SELECT r.txnId AS txnId, t.accountLast4 AS accountLast4, p.accountLast4 AS peerLast4, r.raw AS raw, r.counterparty AS counterparty FROM record r JOIN txn t ON t.id = r.txnId " +
        "LEFT JOIN txn p ON p.id = t.transferPeerId WHERE t.direction = 'DEBIT' AND (t.category = 'CARD_BILL' OR t.kind = 'BILL_PAYMENT')")
    suspend fun cardBillRaws(): List<CardBillRaw>
    @Query("SELECT COUNT(*) FROM txn") suspend fun txnCount(): Int

    // reconciliation
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putReconciliation(r: ReconciliationEntity)
    @Query("SELECT * FROM reconciliations") suspend fun reconciliations(): List<ReconciliationEntity>
    @Query("SELECT * FROM reconciliations") fun observeReconciliations(): Flow<List<ReconciliationEntity>>
    @Query("DELETE FROM reconciliations WHERE accountKey = :key AND throughDay = :day") suspend fun deleteReconciliation(key: String, day: Long)
    @Insert suspend fun insertStatementImport(s: StatementImportEntity): Long
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putStatementImport(s: StatementImportEntity)
    @Query("SELECT * FROM statement_imports ORDER BY importedAt DESC, id DESC") suspend fun statementImports(): List<StatementImportEntity>
    @Query("SELECT * FROM statement_imports ORDER BY importedAt DESC, id DESC") fun observeStatementImports(): Flow<List<StatementImportEntity>>
    @Query("SELECT * FROM txn WHERE timestamp BETWEEN :from AND :to") fun observeTxnsBetween(from: Long, to: Long): Flow<List<TxnEntity>>
    @Query("SELECT * FROM record WHERE timestamp BETWEEN :from AND :to") fun observeRecordsBetween(from: Long, to: Long): Flow<List<RecordEntity>>
    @Query("UPDATE record SET accountLast4 = :last4 WHERE txnId = :txnId") suspend fun setRecordsAccount(txnId: Long, last4: String?)

    // records read by on-device AI
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putAiRecord(a: AiRecordEntity)
    @Query("SELECT * FROM ai_records") suspend fun aiRecords(): List<AiRecordEntity>
    @Query("SELECT rawHash FROM ai_records") fun observeAiHashes(): Flow<List<String>>
    @Query("SELECT DISTINCT r.txnId FROM record r JOIN ai_records a ON a.rawHash = r.rawHash") fun observeAiTxnIds(): Flow<List<Long>>
    @Query("SELECT raw FROM record WHERE source = 'SMS' UNION SELECT body FROM unparsed") suspend fun knownSmsTexts(): List<String>
    @Query("SELECT * FROM unparsed WHERE id = :id") suspend fun unparsed(id: Long): UnparsedEntity?

    // smarter duplicates: learned merchant pairs, the scan and the balance chain (only live records have a timed balance)
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putMerchantPair(p: MerchantAliasEntity)
    @Query("SELECT * FROM merchant_aliases ORDER BY a, b") suspend fun merchantPairs(): List<MerchantAliasEntity>
    @Query("DELETE FROM merchant_aliases WHERE a = :a AND b = :b") suspend fun deleteMerchantPair(a: String, b: String)

    // why records were combined (explain-transaction spec)
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putMergeReason(r: MergeReasonEntity)
    @Query("SELECT * FROM merge_reasons ORDER BY rawHash") suspend fun mergeReasons(): List<MergeReasonEntity>
    @Query("SELECT * FROM merge_reasons") fun observeMergeReasons(): Flow<List<MergeReasonEntity>>
    @Query("DELETE FROM merge_reasons WHERE rawHash = :hash") suspend fun deleteMergeReason(hash: String)
    @Query("SELECT * FROM record ORDER BY timestamp, id") suspend fun allRecords(): List<RecordEntity>
    @Query("SELECT * FROM txn WHERE timestamp BETWEEN :from AND :to") suspend fun txnsBetween(from: Long, to: Long): List<TxnEntity>
    @Query("SELECT DISTINCT accountLast4 FROM record WHERE balancePaise IS NOT NULL AND accountLast4 IS NOT NULL AND accountLast4 != '' AND source != 'STATEMENT'")
    suspend fun balanceAccounts(): List<String>
    @Query("SELECT * FROM record WHERE balancePaise IS NOT NULL AND source != 'STATEMENT' AND accountLast4 IN (:accounts) AND txnId != :notTxn AND timestamp < :before " +
        "ORDER BY timestamp DESC, id DESC LIMIT 1")
    suspend fun balanceBefore(accounts: List<String>, notTxn: Long, before: Long): RecordEntity?
    @Query("SELECT * FROM record WHERE balancePaise IS NOT NULL AND source != 'STATEMENT' AND accountLast4 IN (:accounts) AND txnId != :notTxn AND timestamp > :after " +
        "ORDER BY timestamp, id LIMIT 1")
    suspend fun balanceAfter(accounts: List<String>, notTxn: Long, after: Long): RecordEntity?

    /** Drops SKIP rows whose occurrence is long past. */
    @Query("DELETE FROM dismissals WHERE untilEpochDay IS NOT NULL AND untilEpochDay < :today") suspend fun pruneDismissals(today: Long)
}

data class SourceCount(val source: Source, val n: Int)

@Database(
    entities = [TxnEntity::class, RecordEntity::class, ReviewEntity::class, CategoryOverrideEntity::class, BudgetEntity::class, UnparsedEntity::class,
        CardEventEntity::class, DeletedHashEntity::class, DismissalEntity::class, AccountEntity::class, SelfIdEntity::class,
        ReconciliationEntity::class, StatementImportEntity::class, AiRecordEntity::class, MerchantAliasEntity::class,
        MergeReasonEntity::class],
    version = 8,
    exportSchema = true,
)
@TypeConverters(Converters::class)
abstract class AppDatabase : RoomDatabase() {
    abstract fun txns(): TxnDao

    companion object {
        const val NAME = "paisalens.db"

        fun open(context: Context): AppDatabase {
            System.loadLibrary("sqlcipher")
            val factory = SupportOpenHelperFactory(DbKey.passphrase(context))
            return Room.databaseBuilder(context, AppDatabase::class.java, NAME)
                .openHelperFactory(factory)
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8)
                .build()
        }
    }
}

/** SQL for each schema step, shared with the JVM migration test (MigrationSqlTest). */
object Migrations {
    /** v2: credit-card statements and limits. */
    val V1_TO_V2 = listOf(
        "CREATE TABLE IF NOT EXISTS `card_events` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `cardLast4` TEXT NOT NULL, " +
            "`issuer` TEXT NOT NULL, `type` TEXT NOT NULL, `amountPaise` INTEGER NOT NULL, `minDuePaise` INTEGER, `dueDate` INTEGER, " +
            "`timestamp` INTEGER NOT NULL, `rawHash` TEXT NOT NULL)",
        "CREATE UNIQUE INDEX IF NOT EXISTS `index_card_events_rawHash` ON `card_events` (`rawHash`)",
    )

    /** v3: tombstones of deleted records, and dismissed / hidden items. */
    val V2_TO_V3 = listOf(
        "CREATE TABLE IF NOT EXISTS `deleted_hashes` (`rawHash` TEXT NOT NULL, `deletedAt` INTEGER, PRIMARY KEY(`rawHash`))",
        "CREATE TABLE IF NOT EXISTS `dismissals` (`key` TEXT NOT NULL, `kind` TEXT NOT NULL, `untilEpochDay` INTEGER, `createdAt` INTEGER NOT NULL, PRIMARY KEY(`key`))",
    )

    /** v4: the user's accounts (nickname, type, mine, linked card) and own names / UPI IDs. Same tables on iOS. */
    val V3_TO_V4 = listOf(
        "CREATE TABLE IF NOT EXISTS `accounts` (`key` TEXT NOT NULL, `last4` TEXT NOT NULL, `bank` TEXT, `type` TEXT, `nickname` TEXT, " +
            "`mine` INTEGER NOT NULL DEFAULT 1, `linkedTo` TEXT, `manual` INTEGER NOT NULL DEFAULT 0, `createdAt` INTEGER NOT NULL, PRIMARY KEY(`key`))",
        "CREATE TABLE IF NOT EXISTS `self_ids` (`value` TEXT NOT NULL, `kind` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, PRIMARY KEY(`value`))",
    )

    /** v5: reconciliation marks and what each statement import read. Same tables on iOS. */
    val V4_TO_V5 = listOf(
        "CREATE TABLE IF NOT EXISTS `reconciliations` (`accountKey` TEXT NOT NULL, `throughDay` INTEGER NOT NULL, `closingPaise` INTEGER, `createdAt` INTEGER NOT NULL, PRIMARY KEY(`accountKey`, `throughDay`))",
        "CREATE TABLE IF NOT EXISTS `statement_imports` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `accountKey` TEXT, `fileName` TEXT, `fromDay` INTEGER, `toDay` INTEGER, " +
            "`openingPaise` INTEGER, `closingPaise` INTEGER, `rows` INTEGER, `skipped` INTEGER, `skippedText` TEXT, `importedAt` INTEGER NOT NULL)",
    )

    /** v6: rawHashes of records read by on-device AI (the "AI" badge). Same table on iOS. */
    val V5_TO_V6 = listOf(
        "CREATE TABLE IF NOT EXISTS `ai_records` (`rawHash` TEXT NOT NULL, `createdAt` INTEGER, PRIMARY KEY(`rawHash`))",
    )

    /** v7: merchant pairs learned from "Same payment?" answers. Same table on iOS. */
    val V6_TO_V7 = listOf(
        "CREATE TABLE IF NOT EXISTS `merchant_aliases` (`a` TEXT NOT NULL, `b` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, " +
            "`same` INTEGER NOT NULL DEFAULT 1, `amountPaise` INTEGER NOT NULL DEFAULT 0, `day` INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(`a`, `b`))",
    )

    /** v8: why records were combined ("Why this?"). Same table on iOS. */
    val V7_TO_V8 = listOf(
        "CREATE TABLE IF NOT EXISTS `merge_reasons` (`rawHash` TEXT NOT NULL, `withHash` TEXT, `code` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, PRIMARY KEY(`rawHash`))",
    )
}

/** Adds the card_events table; existing data is untouched. */
val MIGRATION_1_2 = object : androidx.room.migration.Migration(1, 2) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        Migrations.V1_TO_V2.forEach(db::execSQL)
    }
}

/** Adds the deleted_hashes and dismissals tables; existing data is untouched. */
val MIGRATION_2_3 = object : androidx.room.migration.Migration(2, 3) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        Migrations.V2_TO_V3.forEach(db::execSQL)
    }
}

/** Adds the accounts and self_ids tables; existing data is untouched. */
val MIGRATION_3_4 = object : androidx.room.migration.Migration(3, 4) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        Migrations.V3_TO_V4.forEach(db::execSQL)
    }
}

/** Adds the reconciliations and statement_imports tables; existing data is untouched. */
val MIGRATION_4_5 = object : androidx.room.migration.Migration(4, 5) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        Migrations.V4_TO_V5.forEach(db::execSQL)
    }
}

/** Adds the ai_records table; existing data is untouched. */
val MIGRATION_5_6 = object : androidx.room.migration.Migration(5, 6) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        Migrations.V5_TO_V6.forEach(db::execSQL)
    }
}

/** Adds the merchant_aliases table; existing data is untouched. */
val MIGRATION_6_7 = object : androidx.room.migration.Migration(6, 7) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        Migrations.V6_TO_V7.forEach(db::execSQL)
    }
}

/** Adds the merge_reasons table; existing data is untouched. */
val MIGRATION_7_8 = object : androidx.room.migration.Migration(7, 8) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        Migrations.V7_TO_V8.forEach(db::execSQL)
    }
}
