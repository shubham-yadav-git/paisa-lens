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
}

data class SourceCount(val source: Source, val n: Int)

@Database(
    entities = [TxnEntity::class, RecordEntity::class, ReviewEntity::class, CategoryOverrideEntity::class, BudgetEntity::class, UnparsedEntity::class],
    version = 1,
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
                .build()
        }
    }
}
