package com.shubhamy.paisalens.core

import java.time.Instant
import java.time.ZoneId
import kotlin.math.abs

/**
 * Decides how a newly parsed record relates to transactions already stored.
 *
 * Rules, in order:
 *  1. Exact same raw record (same hash; notifications hash on their system key so re-posts collapse),
 *     or for SMS the same text from the same sender within 30 minutes (redelivery, live vs inbox copy) -> [Decision.Duplicate].
 *  2. Same reference number (UTR/RRN):
 *       same direction     -> [Decision.Merge], even from the same source (banks can send two SMS for one debit).
 *       opposite direction -> reversal/refund offsets the original, otherwise it is a transfer between
 *                             the user's own accounts -> [Decision.Link]. Never merged.
 *  3. No shared reference: score candidates on amount, direction, time, account and merchant.
 *       Only records from a *different* source than everything already in the transaction can merge,
 *       so two genuine ₹20 payments seconds apart stay two transactions.
 *       Score >= [AUTO_MERGE] merges; [ASK] .. AUTO_MERGE asks the user.
 *  4. A debit and a credit of the same amount on two different own accounts within minutes looks like a
 *     self-transfer. With an [AccountBook] (the user's accounts) a pair between two MINE accounts is
 *     linked as a transfer ([AccountRules.canPair]); otherwise it is suggested to the user.
 *
 * With a book, a linked debit card and its bank account count as the same account ([AccountBook.same]).
 */
object Matcher {

    const val AUTO_MERGE = 70
    const val ASK = 50
    const val NEAR_DUP_WINDOW_MS = 30 * 60_000L
    const val LIVE_WINDOW_MS = 10 * 60_000L

    /** A stored transaction as the matcher sees it. */
    data class Candidate(
        val txnId: Long,
        val amountPaise: Long,
        val direction: Direction,
        val kind: Kind,
        val timestamp: Long,
        val records: List<ParsedRecord>,
        /** Already one side of a transfer. */
        val linked: Boolean = false,
    ) {
        val refs: Set<String> get() = records.mapNotNull { it.ref?.let(::normRef) }.toSet()
        val sources: Set<Source> get() = records.map { it.source }.toSet()
        val accounts: Set<String> get() = records.mapNotNull { it.accountLast4 }.toSet()
    }

    enum class LinkType { TRANSFER, OFFSET }

    sealed interface Decision {
        data object Duplicate : Decision
        data object New : Decision
        data class Merge(val txnId: Long, val score: Int) : Decision
        data class Link(val txnId: Long, val type: LinkType) : Decision
        /** Probably the same payment / a transfer; ask the user. The record is stored as a new transaction meanwhile. */
        data class Ask(val txnId: Long, val score: Int, val asTransfer: Boolean = false) : Decision
    }

    fun normRef(r: String) = r.uppercase().trimStart('0')

    fun decide(record: ParsedRecord, candidates: List<Candidate>, zone: ZoneId = ZoneId.systemDefault(), book: AccountBook = AccountBook.EMPTY): Decision {
        // 1. duplicates of an already stored raw record
        for (c in candidates) for (r in c.records) {
            if (r.rawHash == record.rawHash) return Decision.Duplicate
            // SMS only: identical text from the same sender within minutes is a carrier redelivery.
            if (record.source == Source.SMS && r.source == Source.SMS && r.sender.equals(record.sender, true) && r.raw.trim() == record.raw.trim() &&
                abs(r.timestamp - record.timestamp) <= NEAR_DUP_WINDOW_MS) return Decision.Duplicate
            // The same statement row (text includes its running balance) imported again from a renamed
            // file or with different account digits.
            if (record.source == Source.STATEMENT && r.source == Source.STATEMENT && r.timestamp == record.timestamp &&
                r.raw.isNotEmpty() && r.raw.equals(record.raw, ignoreCase = true)) return Decision.Duplicate
        }

        if (record.kind == Kind.FAILED) return Decision.New

        // 2. shared reference number
        val ref = record.ref?.let(::normRef)?.takeIf { it.length >= 6 }
        if (ref != null) {
            val same = candidates.filter { ref in it.refs }
            same.firstOrNull { it.direction == record.direction && it.amountPaise == record.amountPaise }
                ?.let { return Decision.Merge(it.txnId, 100) }
            same.firstOrNull { it.direction == record.direction }
                ?.let { return Decision.Ask(it.txnId, 60) } // same ref but different amount: odd, ask
            same.firstOrNull { it.direction != record.direction }?.let { other ->
                val offset = record.kind in OFFSET_KINDS || other.kind in OFFSET_KINDS
                return Decision.Link(other.txnId, if (offset) LinkType.OFFSET else LinkType.TRANSFER)
            }
        }

        // 3. fuzzy match
        var best: Pair<Candidate, Int>? = null
        var tie = false
        for (c in candidates) {
            val s = score(record, c, ref, zone, book) ?: continue
            val b = best
            if (b == null || s > b.second) { best = c to s; tie = false } else if (s == b.second) tie = true
        }
        best?.let { (c, s) ->
            if (s >= AUTO_MERGE && !tie) return Decision.Merge(c.txnId, s)
            if (s >= ASK) return Decision.Ask(c.txnId, s)
        }

        // 4. transfer between two of the user's own accounts
        if (book.enabled && record.accountLast4 != null) {
            val side = AccountRules.Side(0, record.amountPaise, record.direction, record.kind, record.accountLast4, record.timestamp, record.source == Source.STATEMENT)
            val fits = candidates.filter { !it.linked && AccountRules.canPair(side, it.side(), book, zone) }
            val closest = fits.minOfOrNull { abs(it.timestamp - record.timestamp) }
            val best = fits.filter { abs(it.timestamp - record.timestamp) == closest }
            if (best.size == 1) return Decision.Link(best.single().txnId, LinkType.TRANSFER)
        }
        if (record.accountLast4 != null && record.source == Source.SMS) {
            candidates.firstOrNull { c ->
                c.direction == record.direction.opposite() && c.amountPaise == record.amountPaise &&
                    abs(c.timestamp - record.timestamp) <= LIVE_WINDOW_MS &&
                    c.accounts.isNotEmpty() && record.accountLast4 !in c.accounts
            }?.let { return Decision.Ask(it.txnId, ASK, asTransfer = true) }
        }
        return Decision.New
    }

    private val OFFSET_KINDS = setOf(Kind.REVERSAL, Kind.REFUND)

    /** Null when the record cannot be the same payment as [c]. */
    private fun Candidate.side() = AccountRules.Side(txnId, amountPaise, direction, kind, records.firstNotNullOfOrNull { it.accountLast4 }, timestamp,
        records.isNotEmpty() && records.all { it.source == Source.STATEMENT })

    internal fun score(r: ParsedRecord, c: Candidate, normRef: String?, zone: ZoneId, book: AccountBook = AccountBook.EMPTY): Int? {
        fun same(a: String, b: String) = if (book.enabled) book.same(a, b) else sameAccount(a, b)
        if (r.amountPaise != c.amountPaise || r.direction != c.direction) return null
        // Two copies from the same feed can't be one payment (two SMS, two rows of one statement).
        // Different statement files (a PhonePe statement and a bank statement) are different feeds.
        if (c.records.any { sameFeed(it, r) }) return null
        // two different reference numbers mean two different payments
        if (normRef != null && c.refs.isNotEmpty() && normRef !in c.refs) return null
        if (r.accountLast4 != null && c.accounts.isNotEmpty() && c.accounts.none { same(it, r.accountLast4) }) return null

        val statementInvolved = r.source == Source.STATEMENT || Source.STATEMENT in c.sources
        val orderInvolved = r.source == Source.ORDER || Source.ORDER in c.sources
        val dt = abs(r.timestamp - c.timestamp)
        var score = 0
        when {
            statementInvolved -> {
                val days = abs(dayOf(r.timestamp, zone) - dayOf(c.timestamp, zone))
                if (days > 1) return null
                score += if (days == 0L) 50 else 40
            }
            orderInvolved -> {
                if (dt > 36 * 3_600_000L) return null
                score += 50
            }
            else -> {
                if (dt > LIVE_WINDOW_MS) return null
                score += 50
                if (dt <= 2 * 60_000L) score += 15
            }
        }
        if (r.accountLast4 != null && c.accounts.any { same(it, r.accountLast4) }) score += 15
        val names = c.records.mapNotNull { it.counterparty }
        val nameSim = r.counterparty?.let { n -> names.maxOfOrNull { Similarity.merchant(n, it) } } ?: 0.0
        score += when {
            nameSim >= 0.8 -> 25
            nameSim >= 0.5 -> 15
            else -> 0
        }
        if (orderInvolved && nameSim < 0.5) return null // an order only links to a payment to the same shop
        // A statement row with the same amount on the same day is very likely the same payment,
        // but only auto-merge when something else agrees.
        if (statementInvolved && score < AUTO_MERGE && r.counterparty == null) score = maxOf(score, ASK)
        return score
    }

    private fun sameFeed(a: ParsedRecord, b: ParsedRecord): Boolean =
        a.source == b.source && (a.source != Source.STATEMENT || a.sender.equals(b.sender, ignoreCase = true))

    /** Same last digits (at least 3): "1234" ~ "XX1234" ~ "234". */
    fun sameAccount(a: String, b: String): Boolean {
        val n = minOf(a.length, b.length, 4)
        return n >= 3 && a.takeLast(n) == b.takeLast(n)
    }

    private fun dayOf(ts: Long, zone: ZoneId) = Instant.ofEpochMilli(ts).atZone(zone).toLocalDate().toEpochDay()
}

object Similarity {
    private val NOISE = Regex("""\b(pvt|private|ltd|limited|india|technologies|tech|payments?|online|services?|retail|the|www|com|in|upi)\b""")

    /** Canonical merchant key: "swiggy8@ybl" ~ "SWIGGY" ~ "Bundl Technologies (Swiggy)". */
    fun key(name: String): String {
        val n = name.lowercase()
        val beforeAt = n.substringBefore('@')
        return beforeAt.replace(NOISE, " ").replace(Regex("""[^a-z]"""), "")
    }

    fun merchant(a: String, b: String): Double {
        val ka = key(a); val kb = key(b)
        if (ka.isEmpty() || kb.isEmpty()) return 0.0
        if (ka == kb) return 1.0
        if (ka.length >= 4 && kb.contains(ka) || kb.length >= 4 && ka.contains(kb)) return 0.9
        // bigram Dice coefficient
        fun grams(s: String) = s.windowed(2).toList()
        val ga = grams(ka); val gb = grams(kb).toMutableList()
        if (ga.isEmpty() || gb.isEmpty()) return 0.0
        var hits = 0
        for (g in ga) { val i = gb.indexOf(g); if (i >= 0) { hits++; gb.removeAt(i) } }
        return 2.0 * hits / (ga.size + grams(kb).size)
    }
}
