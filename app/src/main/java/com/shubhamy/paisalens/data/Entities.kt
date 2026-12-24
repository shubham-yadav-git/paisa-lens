package com.shubhamy.paisalens.data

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
    fun toView() = TxnView(id, amountPaise, direction, kind, category, Categorizer.displayName(counterparty), timestamp, channel, timeKnown, excluded)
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
