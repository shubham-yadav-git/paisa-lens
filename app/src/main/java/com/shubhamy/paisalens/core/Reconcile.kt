package com.shubhamy.paisalens.core

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs

/**
 * Reconciliation (docs/specs/reconciliation.md): does what the app has for one account and period
 * match the bank? Pure: the caller loads transactions, records and reviews; everything here works on
 * ids. Mirrored in Reconcile.swift.
 *
 * Balance sums count every transaction that moved money on the account (excluded, not-mine,
 * transfers and adjustments included); only [Kind.FAILED] moved nothing.
 */
object Reconcile {
    /** Sender of the records behind "Accept difference" adjustments. */
    const val ADJUSTMENT_SENDER = "reconcile"
    const val ADJUSTMENT_NOTE = "Reconciliation adjustment"

    data class Txn(val id: Long, val amountPaise: Long, val direction: Direction, val kind: Kind, val timestamp: Long,
                   val accountLast4: String?, val excluded: Boolean = false, val timeKnown: Boolean = true)

    data class Rec(val txnId: Long, val source: Source, val sender: String, val timestamp: Long, val amountPaise: Long,
                   val direction: Direction, val accountLast4: String?, val balancePaise: Long?, val raw: String) {
        val isAdjustment get() = source == Source.MANUAL && sender == ADJUSTMENT_SENDER
    }

    data class Review(val id: Long, val txnId: Long, val otherTxnId: Long)

    /** An account and the cards that count under it. [type] decides whether balances mean money (not for cards and loans). */
    data class Scope(val key: String, val last4: String, val name: String, val members: Set<String>, val type: AccountType = AccountType.SAVINGS) {
        fun has(l: String?): Boolean = l != null && members.any { it == l || Matcher.sameAccount(it, l) }

        companion object {
            fun of(account: Account, book: AccountBook) = Scope(account.key, account.last4, account.shortName,
                setOf(account.last4) + book.accounts.filter { it.linkedTo == account.key }.map { it.last4 }, account.type)
        }
    }

    /** Inclusive epoch days. */
    data class Period(val fromDay: Long, val toDay: Long) {
        fun has(day: Long) = day in fromDay..toDay

        companion object {
            /** The last full calendar month before [today]. */
            fun lastFullMonth(today: LocalDate): Period {
                val first = today.withDayOfMonth(1).minusMonths(1)
                return Period(first.toEpochDay(), first.plusMonths(1).minusDays(1).toEpochDay())
            }
        }
    }

    /** What an import read from a statement, kept so the report can be reopened. */
    data class StatementMeta(val id: Long, val accountKey: String?, val fileName: String, val fromDay: Long, val toDay: Long,
                             val openingPaise: Long?, val closingPaise: Long?, val rows: Int, val skipped: Int,
                             val skippedLines: List<String>, val importedAt: Long)

    /** A row the parser couldn't read; [handled] once a statement row with the same text was added by hand. */
    data class SkippedRow(val text: String, val handled: Boolean, val amountGuess: Long?, val dayGuess: Long?)

    sealed interface BalanceCheck {
        val differencePaise: Long

        /** Opening + credits − debits (rows the app has from the statement) vs the printed closing balance. */
        data class FromStatement(val openingPaise: Long, val creditsPaise: Long, val debitsPaise: Long, val closingPaise: Long,
                                 val skipped: List<SkippedRow>) : BalanceCheck {
            val expectedPaise get() = openingPaise + creditsPaise - debitsPaise
            override val differencePaise get() = closingPaise - expectedPaise
        }

        /** The account's balance quotes (SMS "Avl Bal") vs the app's transactions between them. */
        data class FromApp(val firstPaise: Long, val firstAt: Long, val lastPaise: Long, val lastAt: Long,
                           val creditsPaise: Long, val debitsPaise: Long, val gap: Gap?) : BalanceCheck {
            /** Over the whole period (gaps may partly cancel). */
            val totalDifferencePaise get() = lastPaise - (firstPaise + creditsPaise - debitsPaise)
            /** The first gap's difference: what "Accept difference" closes; 0 when the chain closes. */
            override val differencePaise get() = gap?.differencePaise ?: totalDifferencePaise
        }
    }

    /**
     * The first pair of consecutive balance quotes whose difference isn't explained by the
     * transactions between them. [atTimestamp]: where an adjustment closes it (just before the later quote).
     */
    data class Gap(val fromAt: Long, val toAt: Long, val fromPaise: Long, val toPaise: Long, val netPaise: Long,
                   val txnIds: List<Long>, val atTimestamp: Long) {
        val differencePaise get() = toPaise - fromPaise - netPaise
    }

    enum class MismatchKind { AMOUNT, DATE }
    data class Mismatch(val txnId: Long, val kind: MismatchKind, val statementPaise: Long, val otherPaise: Long, val dayDiff: Long)

    data class Report(
        val scope: Scope,
        val period: Period,
        val statement: StatementMeta?,
        /** Section 1; null when there is nothing to check against. */
        val balance: BalanceCheck?,
        /** Why there's no balance check (shown instead), or null. */
        val balanceNote: String?,
        /** Section 2: added by this import, no SMS / notification / email copy. */
        val newFromStatement: List<Long>,
        /** Section 3, not yet kept. */
        val notOnStatement: List<Long>,
        val keptNotOnStatement: List<Long>,
        /** Section 4, not yet kept. */
        val mismatches: List<Mismatch>,
        /** Section 5: open "same payment?" / "transfer?" questions. */
        val duplicates: List<Review>,
        val throughDay: Long,
        val closingPaise: Long?,
    ) {
        val clean get() = (balance?.differencePaise ?: 0L) == 0L && notOnStatement.isEmpty() && mismatches.isEmpty() && duplicates.isEmpty()
        val isEmpty get() = balance == null && newFromStatement.isEmpty() && notOnStatement.isEmpty() && keptNotOnStatement.isEmpty() && mismatches.isEmpty() && duplicates.isEmpty()
    }

    private fun day(ts: Long, zone: ZoneId) = Instant.ofEpochMilli(ts).atZone(zone).toLocalDate().toEpochDay()
    private fun net(t: Txn) = if (t.kind == Kind.FAILED) 0L else if (t.direction == Direction.CREDIT) t.amountPaise else -t.amountPaise
    private fun signed(r: Rec) = if (r.direction == Direction.CREDIT) r.amountPaise else -r.amountPaise

    /**
     * The report for [scope] over [period]. [txns] and [records] may hold more than the account and
     * period (they're filtered here); [kept] are transactions the user chose to keep as they are.
     */
    fun report(
        scope: Scope, period: Period, txns: List<Txn>, records: List<Rec>, reviews: List<Review>,
        statement: StatementMeta? = null, kept: Set<Long> = emptySet(), zone: ZoneId = ZoneId.systemDefault(),
    ): Report {
        val inScope = txns.filter { scope.has(it.accountLast4) && period.has(day(it.timestamp, zone)) }
            .sortedWith(compareBy<Txn> { it.timestamp }.thenBy { it.id })
        val ids = inScope.mapTo(HashSet()) { it.id }
        val recs = records.filter { it.txnId in ids }.groupBy { it.txnId }
        fun recsOf(t: Txn) = recs[t.id].orEmpty()
        fun isAdjustment(t: Txn) = recsOf(t).let { it.isNotEmpty() && it.all(Rec::isAdjustment) }
        fun stmtRec(t: Txn) = recsOf(t).firstOrNull { it.source == Source.STATEMENT }

        var balance: BalanceCheck? = null
        var note: String? = null
        var closing: Long? = null
        val balanceType = scope.type != AccountType.CREDIT_CARD && scope.type != AccountType.LOAN
        if (!balanceType) note = "Balances on a ${scope.type.label.lowercase()} are limits, not money in the account, so there's no balance check."

        // ---- 1. balance check ----
        if (statement != null && balanceType) {
            val opening = statement.openingPaise; val close = statement.closingPaise
            val skipped = skippedRows(statement, records)
            if (opening != null && close != null) {
                var credits = 0L; var debits = 0L
                for (t in inScope) {
                    val s = stmtRec(t)
                    val v = when {
                        s != null && period.has(day(s.timestamp, zone)) -> signed(s)
                        isAdjustment(t) -> net(t)
                        else -> continue
                    }
                    if (v >= 0) credits += v else debits -= v
                }
                balance = BalanceCheck.FromStatement(opening, credits, debits, close, skipped)
                closing = close
            } else {
                note = "This statement has no opening and closing balance, so the totals can't be checked."
            }
        } else if (balanceType) {
            balance = appChain(inScope, recs, zone)
            closing = (balance as? BalanceCheck.FromApp)?.lastPaise
            if (balance == null) note = "Fewer than two balance messages (\"Avl Bal\") for this account in this period, so there's nothing to check the balance against."
        }

        // ---- 2 and 3: only with a statement, within the dates it covers ----
        val covered = statement?.let { Period(maxOf(it.fromDay, period.fromDay), minOf(it.toDay, period.toDay)) }
        val newFromStatement = if (statement == null) emptyList() else inScope.filter { t ->
            val r = recsOf(t)
            r.isNotEmpty() && r.all { it.source == Source.STATEMENT } && r.any { it.sender.equals(statement.fileName, ignoreCase = true) }
        }.map { it.id }
        val notOn = if (covered == null) emptyList() else inScope.filter { t ->
            covered.has(day(t.timestamp, zone)) && t.kind != Kind.FAILED && stmtRec(t) == null && !isAdjustment(t)
        }.map { it.id }

        // ---- 4. a statement row merged with an alert that disagrees ----
        val mismatches = inScope.mapNotNull { t ->
            val s = stmtRec(t) ?: return@mapNotNull null
            val others = recsOf(t).filter { it.source != Source.STATEMENT && !it.isAdjustment && it.source != Source.ORDER }
            others.firstOrNull { it.amountPaise != s.amountPaise }?.let { return@mapNotNull Mismatch(t.id, MismatchKind.AMOUNT, s.amountPaise, it.amountPaise, abs(day(it.timestamp, zone) - day(s.timestamp, zone))) }
            others.firstOrNull { abs(day(it.timestamp, zone) - day(s.timestamp, zone)) > 1 }?.let { Mismatch(t.id, MismatchKind.DATE, s.amountPaise, it.amountPaise, abs(day(it.timestamp, zone) - day(s.timestamp, zone))) }
        }

        // ---- 5. open questions ----
        val duplicates = reviews.filter { it.txnId in ids || it.otherTxnId in ids }

        return Report(
            scope, period, statement, balance, note, newFromStatement,
            notOn.filter { it !in kept }, notOn.filter { it in kept },
            mismatches.filter { it.txnId !in kept }, duplicates,
            throughDay = statement?.toDay?.coerceAtMost(period.toDay) ?: period.toDay, closingPaise = closing,
        )
    }

    /**
     * Walks the account's balance quotes in order. Statement rows carry no time of day, so only
     * timed quotes (SMS, notifications, email) are used; segment i is (quote i, quote i+1], by the
     * transactions' own order. A gap followed at once by the opposite gap on the same day is the
     * order of same-day rows, not missing money, and is skipped.
     */
    private fun appChain(txns: List<Txn>, recs: Map<Long, List<Rec>>, zone: ZoneId): BalanceCheck.FromApp? {
        data class Obs(val index: Int, val balance: Long, val at: Long)
        val obs = txns.mapIndexedNotNull { i, t ->
            val r = recs[t.id].orEmpty().filter { it.balancePaise != null && it.source != Source.STATEMENT && !it.isAdjustment }
                .maxByOrNull { it.timestamp } ?: return@mapIndexedNotNull null
            Obs(i, r.balancePaise!!, t.timestamp)
        }
        if (obs.size < 2) return null
        val seg = (1 until obs.size).map { k ->
            val a = obs[k - 1]; val b = obs[k]
            val between = txns.subList(a.index + 1, b.index + 1)
            Triple(a, b, between)
        }
        val diffs = seg.map { (a, b, between) -> b.balance - a.balance - between.sumOf(::net) }
        var gapAt = -1
        var k = 0
        while (k < diffs.size) {
            if (diffs[k] != 0L) {
                val sameDay = k + 1 < diffs.size && diffs[k] + diffs[k + 1] == 0L && day(seg[k].second.at, zone) == day(seg[k + 1].first.at, zone) &&
                    (day(seg[k].first.at, zone) == day(seg[k].second.at, zone) || day(seg[k + 1].first.at, zone) == day(seg[k + 1].second.at, zone))
                if (sameDay) { k += 2; continue }
                gapAt = k; break
            }
            k++
        }
        val first = obs.first(); val last = obs.last()
        val all = txns.subList(first.index + 1, last.index + 1)
        val credits = all.filter { it.kind != Kind.FAILED && it.direction == Direction.CREDIT }.sumOf { it.amountPaise }
        val debits = all.filter { it.kind != Kind.FAILED && it.direction == Direction.DEBIT }.sumOf { it.amountPaise }
        val gap = if (gapAt < 0) null else {
            val (a, b, between) = seg[gapAt]
            // The transactions in the gap, and a couple either side.
            val around = txns.subList(maxOf(0, a.index - 1), minOf(txns.size, b.index + 2)).map { it.id }
            Gap(a.at, b.at, a.balance, b.balance, between.sumOf(::net), around, atTimestamp = txns[b.index].timestamp - 1)
        }
        // With a gap the totals still describe the whole period; an "Accept difference" closes the first gap.
        return BalanceCheck.FromApp(first.balance, first.at, last.balance, last.at, credits, debits, gap)
    }

    private val ROW_MONEY = Regex("""(?<![\w/.\-])((?:\d{1,3}(?:,\d{2,3})+|\d+)\.\d{2})(?![\w/])""")
    private val ROW_DATE = Regex("""^\s*(\d{4}-\d{1,2}-\d{1,2}|\d{1,2}[/\-.]\d{1,2}[/\-.]\d{2,4}|\d{1,2}[ \-/][A-Za-z]{3}[ \-/]\d{2,4}|[A-Za-z]{3} \d{1,2}, \d{4})""")

    /** The skipped rows of [s], marked handled once a statement record with that text exists. */
    fun skippedRows(s: StatementMeta, records: List<Rec>): List<SkippedRow> {
        val have = records.filter { it.source == Source.STATEMENT }.mapTo(HashSet()) { it.raw.trim().lowercase() }
        return s.skippedLines.map { line ->
            val (amount, day) = guessRow(line)
            SkippedRow(line, line.trim().lowercase() in have, amount, day)
        }
    }

    /** A first guess at a skipped row's amount and date, for the "Add manually" form. */
    fun guessRow(line: String): Pair<Long?, Long?> {
        val day = ROW_DATE.find(line)?.groupValues?.get(1)?.let { d ->
            Regex("""^(\d{4})-(\d{1,2})-(\d{1,2})$""").find(d)?.let { m ->
                runCatching { LocalDate.of(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt()) }.getOrNull()
            } ?: StatementImporter.parseDate(d)?.toLocalDate()
        }?.toEpochDay()
        val amount = ROW_MONEY.findAll(line).map { it.groupValues[1] }.mapNotNull(Amounts::toPaise).firstOrNull { it > 0 }
        return amount to day
    }

    /** Statement row text for a skipped line added by hand (same text, so it reads as handled). */
    fun manualRowText(line: String) = line.trim()
}
