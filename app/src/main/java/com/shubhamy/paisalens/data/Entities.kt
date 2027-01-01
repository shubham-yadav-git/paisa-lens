package com.shubhamy.paisalens.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.shubhamy.paisalens.core.*

/** A real money movement. One or more [RecordEntity]s describe it. */
@Entity(tableName = "txn", indices = [Index("timestamp"), Index("amountPaise")])
data class TxnEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val amountPaise: Long,
    val direction: Direction,
    val kind: Kind,
    val channel: Channel,
    val timestamp: Long,
    val counterparty: String?,
    val category: Category,
    /** True once the user picked the category; automatic re-categorisation then leaves it alone. */
    val categoryLocked: Boolean = false,
    val accountLast4: String?,
    val ref: String?,
    val timeKnown: Boolean,
    val excluded: Boolean = false,
    /** Id of the other side of a transfer between the user's own accounts. */
    val transferPeerId: Long? = null,
    /** For refunds / reversals: id of the payment they offset. */
    val offsetOfId: Long? = null,
    val note: String? = null,
) {
    /** The payee, or how the money moved when no message named one ([Categorizer.title]). */
    val title get() = Categorizer.title(counterparty, channel, kind, direction)

    /** [book] marks not-mine rows (left out of every total), rolls linked cards up to their account and names the account. */
    fun toView(book: AccountBook) = TxnView(id, amountPaise, direction, kind, category, title, timestamp, channel, timeKnown, excluded,
        accountLast4, counterparty, notMine = book.isNotMine(accountLast4), rollupLast4 = book.rootLast4(accountLast4),
        accountName = accountLast4?.let { book.shortName(it) }, named = !counterparty.isNullOrBlank())
}

/** One raw observation (SMS, notification, statement row, order). */
@Entity(tableName = "record", indices = [Index("txnId"), Index(value = ["rawHash"], unique = true), Index("ref"), Index("timestamp")])
data class RecordEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val txnId: Long,
    val source: Source,
    val sender: String,
    val timestamp: Long,
    val amountPaise: Long,
    val direction: Direction,
    val kind: Kind,
    val channel: Channel,
    val ref: String?,
    val accountLast4: String?,
    val counterparty: String?,
    val balancePaise: Long?,
    val rawHash: String,
    val raw: String,
) {
    fun toParsed() = ParsedRecord(source, sender, timestamp, amountPaise, direction, kind, channel, ref, accountLast4, counterparty, balancePaise, rawHash, raw)

    companion object {
        fun from(txnId: Long, r: ParsedRecord) = RecordEntity(0, txnId, r.source, r.sender, r.timestamp, r.amountPaise, r.direction, r.kind,
            r.channel, r.ref?.let(Matcher::normRef), r.accountLast4, r.counterparty, r.balancePaise, r.rawHash, r.raw)
    }
}

/** "Are these the same payment?" / "Is this a transfer between your accounts?" questions. */
@Entity(tableName = "review", indices = [Index("txnId"), Index("otherTxnId")])
data class ReviewEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val txnId: Long,
    val otherTxnId: Long,
    val asTransfer: Boolean,
    val score: Int,
    val resolved: Boolean = false,
)

/** User rule: everything from this merchant goes to this category. */
@Entity(tableName = "category_override")
data class CategoryOverrideEntity(@PrimaryKey val merchantKey: String, val category: Category)

/** Monthly budget; category null = overall budget (stored as "ALL"). */
@Entity(tableName = "budget")
data class BudgetEntity(@PrimaryKey val key: String, val monthlyPaise: Long)

/** Bank-like SMS that no template understood, shown so the user can see what was skipped. */
@Entity(tableName = "unparsed", indices = [Index(value = ["rawHash"], unique = true)])
data class UnparsedEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val sender: String,
    val timestamp: Long,
    val body: String,
    val rawHash: String,
    val dismissed: Boolean = false,
)

/** A credit-card statement, available limit or credit limit read from an SMS ([CardAlerts]). */
@Entity(tableName = "card_events", indices = [Index(value = ["rawHash"], unique = true)])
data class CardEventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val cardLast4: String,
    val issuer: String,
    val type: CardEventType,
    /** Total due (statement), available limit (LIMIT) or credit limit (CREDIT_LIMIT). */
    val amountPaise: Long,
    val minDuePaise: Long?,
    /** Due date as epoch day. */
    val dueDate: Long?,
    val timestamp: Long,
    val rawHash: String,
) {
    fun toEvent() = CardEvent(type, cardLast4, issuer, amountPaise, minDuePaise, dueDate?.let(java.time.LocalDate::ofEpochDay), timestamp)

    companion object {
        fun from(e: CardEvent, rawHash: String) =
            CardEventEntity(0, e.cardLast4, e.issuer, e.type, e.amountPaise, e.minDuePaise, e.dueDate?.toEpochDay(), e.timestamp, rawHash)
    }
}

/** The columns of a record needed for account balances. */
data class BalanceRow(val source: Source, val sender: String, val accountLast4: String?, val balancePaise: Long?, val timestamp: Long) {
    fun toObservation() = BalanceObservation(source, sender, accountLast4, balancePaise, timestamp)
}

/** Tombstone: a record the user deleted. Ingestion skips any record with this rawHash. */
@Entity(tableName = "deleted_hashes")
data class DeletedHashEntity(@PrimaryKey val rawHash: String, val deletedAt: Long?)

/** Something the user dismissed or hid ([DismissalKind]); [untilEpochDay] null = forever. */
@Entity(tableName = "dismissals")
data class DismissalEntity(@PrimaryKey val key: String, val kind: String, val untilEpochDay: Long?, val createdAt: Long) {
    /** Null for a kind this version doesn't know (e.g. from a newer backup). */
    fun toDismissal() = runCatching { DismissalKind.valueOf(kind) }.getOrNull()?.let { Dismissal(key, it, untilEpochDay, createdAt) }

    companion object {
        fun from(d: Dismissal) = DismissalEntity(d.key, d.kind.name, d.untilEpochDay, d.createdAt)
    }
}

/**
 * An account, card or wallet the user named, typed, marked not mine or added by hand ([AccountSetting]).
 * Auto-detected accounts without edits are not stored. Same table on iOS.
 */
@Entity(tableName = "accounts")
data class AccountEntity(
    @PrimaryKey val key: String,
    val last4: String,
    val bank: String?,
    /** [AccountType] name, or null = auto-guessed. */
    val type: String?,
    val nickname: String?,
    @ColumnInfo(defaultValue = "1") val mine: Boolean = true,
    /** Key of the account a debit card draws from. */
    val linkedTo: String?,
    @ColumnInfo(defaultValue = "0") val manual: Boolean = false,
    val createdAt: Long,
) {
    fun toSetting() = AccountSetting(key, last4, bank, AccountType.of(type), nickname, mine, linkedTo, manual, createdAt)

    companion object {
        fun from(s: AccountSetting) = AccountEntity(s.key, s.last4, s.bank, s.type?.name, s.nickname, s.mine, s.linkedTo, s.manual, s.createdAt)
    }
}

/** One of the user's own names or UPI IDs, for self-transfer detection ([SelfId]). */
@Entity(tableName = "self_ids")
data class SelfIdEntity(@PrimaryKey val value: String, val kind: String, val createdAt: Long) {
    fun toSelfId() = runCatching { SelfIdKind.valueOf(kind) }.getOrNull()?.let { SelfId(value, it, createdAt) }

    companion object {
        fun from(s: SelfId) = SelfIdEntity(s.value, s.kind.name, s.createdAt)
    }
}

/** Per account and sender: how often it appears, for auto-detecting accounts. */
data class AccountUsageRow(val last4: String, val sender: String, val source: Source, val n: Int, val lastSeen: Long,
                           val debitCardHits: Int, val creditCardHits: Int) {
    fun toUsage() = AccountUsage(last4, sender, source, n, lastSeen, debitCardHits, creditCardHits)
}

/** Transactions per account. */
data class AccountTxnCount(val last4: String, val n: Int, val lastSeen: Long)

/** A bill-payment debit's text and transfer peer, for telling which card it pays. */
data class CardBillRaw(val txnId: Long, val accountLast4: String?, val peerLast4: String?, val raw: String, val counterparty: String? = null) {
    fun toRow() = AccountRules.CardBillRow(txnId, accountLast4, peerLast4, raw, counterparty)
}

/** The parts of a record the account rules read. */
data class RecordSlim(val txnId: Long, val source: Source, val accountLast4: String?, val counterparty: String?, val ref: String?, val raw: String)

/** "Reconciled through [throughDay]" for an account ([accountKey] as in [AccountEntity]). Same table on iOS. */
@Entity(tableName = "reconciliations", primaryKeys = ["accountKey", "throughDay"])
data class ReconciliationEntity(val accountKey: String, val throughDay: Long, val closingPaise: Long?, val createdAt: Long)

/**
 * What one statement import read: period, opening / closing balance, rows and the skipped rows' text
 * (JSON array of strings, capped), so its reconciliation report can be reopened. Same table on iOS.
 */
@Entity(tableName = "statement_imports")
data class StatementImportEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val accountKey: String?,
    val fileName: String?,
    val fromDay: Long?,
    val toDay: Long?,
    val openingPaise: Long?,
    val closingPaise: Long?,
    val rows: Int?,
    val skipped: Int?,
    val skippedText: String?,
    val importedAt: Long,
) {
    fun toMeta(): Reconcile.StatementMeta? {
        val from = fromDay ?: return null
        val to = toDay ?: return null
        return Reconcile.StatementMeta(id, accountKey, fileName ?: "statement", from, to, openingPaise, closingPaise, rows ?: 0, skipped ?: 0,
            skippedLinesOf(skippedText), importedAt)
    }

    companion object {
        /** What [r] read, for a statement imported for [accountKey]; null for a UPI-app statement or one with no rows. */
        fun of(r: StatementImporter.Report, accountKey: String?, fileName: String, importedAt: Long, zone: java.time.ZoneId = java.time.ZoneId.systemDefault()): StatementImportEntity? {
            if (r.upiApp || r.records.isEmpty()) return null
            val days = r.records.map { java.time.Instant.ofEpochMilli(it.timestamp).atZone(zone).toLocalDate().toEpochDay() }
            return StatementImportEntity(0, accountKey, fileName, days.min(), days.max(), r.openingPaise, r.closingPaise, r.records.size, r.skippedRows,
                skippedTextOf(r.skippedLines), importedAt)
        }

        fun skippedLinesOf(json: String?): List<String> = runCatching {
            val a = org.json.JSONArray(json ?: return emptyList())
            (0 until a.length()).map { a.getString(it) }
        }.getOrDefault(emptyList())

        fun skippedTextOf(lines: List<String>): String =
            org.json.JSONArray().apply { lines.take(StatementImporter.MAX_SKIPPED_LINES).forEach { put(it.take(StatementImporter.MAX_SKIPPED_LINE_CHARS)) } }.toString()
    }
}

/** A record read by the on-device model (its rawHash), so the "AI" badge survives. Same table on iOS. */
@Entity(tableName = "ai_records")
data class AiRecordEntity(@PrimaryKey val rawHash: String, val createdAt: Long?)

/**
 * Two merchant keys the user said are one ([same]) or are not (then for [amountPaise] on [day]),
 * from answers to "Same payment?" ([MerchantPair]). `a < b`. Same table on iOS.
 */
@Entity(tableName = "merchant_aliases", primaryKeys = ["a", "b"])
data class MerchantAliasEntity(
    val a: String,
    val b: String,
    val createdAt: Long,
    @ColumnInfo(defaultValue = "1") val same: Boolean = true,
    @ColumnInfo(defaultValue = "0") val amountPaise: Long = 0,
    @ColumnInfo(defaultValue = "0") val day: Long = 0,
) {
    fun toPair() = MerchantPair(a, b, createdAt, same, amountPaise, day)

    companion object {
        fun from(p: MerchantPair) = MerchantAliasEntity(p.a, p.b, p.createdAt, p.same, p.amountPaise, p.day)
    }
}

/**
 * Why a record joined the others of its transaction, recorded at merge time (docs/specs/explain-transaction.md).
 * One row per joined record; [withHash] is the record that showed it was the same payment. Same table on iOS.
 * [code] is a [Matcher.MergeCode] value, kept as text so a code from a newer version is skipped, not fatal.
 */
@Entity(tableName = "merge_reasons")
data class MergeReasonEntity(@PrimaryKey val rawHash: String, val withHash: String?, val code: String, val createdAt: Long)
