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
 *     linked as a transfer ([AccountRules.canPair]); otherwise it is suggested to the user. Neither happens when
 *     a side names somebody else and neither says it's the user's own ([AccountRules.thirdPartyBlocks]).
 *
 * With a book, a linked debit card and its bank account count as the same account ([AccountBook.same]).
 *
 * Before the scoring in 3 (docs/specs/smarter-duplicates.md): hard vetoes ([mayBeSame]), then the account
 * balances ([BalanceEvidence], [DuplicateEvidence.chain]) can prove one payment or two, and a pair the
 * user called different is left alone. Mirrors ios/PaisaLens/Core/Matcher.swift.
 */
object Matcher {

    const val AUTO_MERGE = 70
    const val ASK = 50
    const val NEAR_DUP_WINDOW_MS = 30 * 60_000L
    const val LIVE_WINDOW_MS = 10 * 60_000L
    /** Two exact times further apart than this are two payments (bank messages and notifications). */
    const val FAR_APART_MS = 30 * 60_000L
    /** Balance-proven: the same payment. */
    const val PROVEN = 100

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

    /** The record's reference when it is long enough to identify a payment. */
    fun usableRef(r: ParsedRecord): String? = r.ref?.let(::normRef)?.takeIf { it.length >= 6 }

    /** Why two records were combined, strongest first. [code]: the `merge_reasons.code` / backup value on both platforms. */
    enum class MergeCode(val code: String) {
        REF("ref"), BALANCE("balance"), BALANCE_CHAIN("balance_chain"), MERCHANT("merchant"), SIMILAR("similar"), TIME("time"), CONFIRMED("confirmed");

        companion object {
            fun of(code: String?): MergeCode? = entries.firstOrNull { it.code == code }
        }
    }

    /** Why a pair can't (or won't) be called one payment (the per-transaction duplicate check). */
    enum class RuledOut {
        FAILED, AMOUNT, DIRECTION, SAME_FEED, REFERENCE, ACCOUNT, FAR_APART, DAYS, ORDER_WINDOW,
        BALANCE_TWO, SAID_DIFFERENT, DIFFERENT_MERCHANT, NOT_ENOUGH,
        /** Set by the repository: a transfer / refund pair, a reconciliation adjustment, a question already answered. */
        LINKED, ADJUSTMENT, ANSWERED,
    }

    /** The balances' say: printed on both sides first, else the account's balance chain (second = true). */
    fun balanceVerdict(r: ParsedRecord, c: Candidate, book: AccountBook, evidence: DuplicateEvidence): Pair<BalanceVerdict, Boolean> {
        var v = BalanceEvidence.direct(r, c, book)
        if (v == BalanceVerdict.SAME && evidence.reversedBetween(r, c)) v = BalanceVerdict.UNKNOWN
        if (v != BalanceVerdict.UNKNOWN) return v to false
        return evidence.chain(r, c) to true
    }

    /** The reason behind a merge of [r] into [c], from the rules [decide] used, and the record of [c] that shows it. Strongest evidence first. */
    fun mergeReason(r: ParsedRecord, c: Candidate, book: AccountBook = AccountBook.EMPTY, evidence: DuplicateEvidence = DuplicateEvidence()): Pair<MergeCode, ParsedRecord?> {
        val closest = c.records.minByOrNull { abs(it.timestamp - r.timestamp) }
        usableRef(r)?.let { ref -> c.records.firstOrNull { it.ref?.let(::normRef) == ref }?.let { return MergeCode.REF to it } }
        val (balance, chained) = balanceVerdict(r, c, book, evidence)
        if (balance == BalanceVerdict.SAME) {
            if (chained) return MergeCode.BALANCE_CHAIN to closest
            return MergeCode.BALANCE to (c.records.firstOrNull { it.balancePaise == r.balancePaise } ?: closest)
        }
        r.counterparty?.let { n ->
            val best = c.records.mapNotNull { o -> o.counterparty?.let { o to evidence.aliases.similarity(n, it, evidence.learned) } }.maxByOrNull { it.second }
            if (best != null && best.second >= 0.5) return (if (best.second >= 0.8) MergeCode.MERCHANT else MergeCode.SIMILAR) to best.first
        }
        return MergeCode.TIME to closest
    }

    fun decide(record: ParsedRecord, candidates: List<Candidate>, zone: ZoneId = ZoneId.systemDefault(), book: AccountBook = AccountBook.EMPTY,
               evidence: DuplicateEvidence = DuplicateEvidence()): Decision {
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
        val ref = usableRef(record)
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

        // 3. balances, then fuzzy match
        val proven = mutableListOf<Candidate>()
        var best = mutableListOf<Candidate>()
        var bestScore = 0
        for (c in candidates) {
            if (!mayBeSame(record, c, ref, zone, book)) continue
            val balance = balanceVerdict(record, c, book, evidence).first
            if (balance == BalanceVerdict.TWO) continue // never merged, never asked
            if (balance == BalanceVerdict.SAME) { proven += c; continue }
            if (knownDifferent(record, c, zone, evidence)) continue
            val s = score(record, c, zone, book, evidence) ?: continue
            if (best.isEmpty() || s > bestScore) { best = mutableListOf(c); bestScore = s } else if (s == bestScore) best += c
        }
        if (proven.isNotEmpty()) {
            if (proven.size == 1) return Decision.Merge(proven[0].txnId, PROVEN)
            if (evidence.pairOneToOne && interchangeable(record, proven)) return Decision.Merge(closest(record, proven).txnId, PROVEN)
            return Decision.Ask(closest(record, proven).txnId, PROVEN)
        }
        best.firstOrNull()?.let { c ->
            if (bestScore >= AUTO_MERGE) {
                if (best.size == 1) return Decision.Merge(c.txnId, bestScore)
                // Count check: N rows and K live copies of one payment are paired one-to-one.
                if (evidence.pairOneToOne && interchangeable(record, best) && best.all { nameSimilarity(record, it, evidence) >= 0.8 })
                    return Decision.Merge(closest(record, best).txnId, bestScore)
            }
            if (bestScore >= ASK) return Decision.Ask(c.txnId, bestScore)
        }

        // 4. transfer between two of the user's own accounts
        val side = AccountRules.Side(0, record.amountPaise, record.direction, record.kind, record.accountLast4, record.timestamp, record.source == Source.STATEMENT,
            listOfNotNull(record.counterparty), listOf(record.raw))
        if (book.enabled && record.accountLast4 != null) {
            val fits = candidates.filter { !it.linked && AccountRules.canPair(side, it.side(), book, zone) }
            val closest = fits.minOfOrNull { abs(it.timestamp - record.timestamp) }
            val best = fits.filter { abs(it.timestamp - record.timestamp) == closest }
            if (best.size == 1) return Decision.Link(best.single().txnId, LinkType.TRANSFER)
        }
        if (record.accountLast4 != null && record.source == Source.SMS) {
            candidates.firstOrNull { c ->
                c.direction == record.direction.opposite() && c.amountPaise == record.amountPaise &&
                    abs(c.timestamp - record.timestamp) <= LIVE_WINDOW_MS &&
                    c.accounts.isNotEmpty() && record.accountLast4 !in c.accounts &&
                    !(book.enabled && AccountRules.thirdPartyBlocks(side, c.side(), book))
            }?.let { return Decision.Ask(it.txnId, ASK, asTransfer = true) }
        }
        return Decision.New
    }

    private val OFFSET_KINDS = setOf(Kind.REVERSAL, Kind.REFUND)

    private fun Candidate.side() = AccountRules.Side(txnId, amountPaise, direction, kind, records.firstNotNullOfOrNull { it.accountLast4 }, timestamp,
        records.isNotEmpty() && records.all { it.source == Source.STATEMENT }, records.mapNotNull { it.counterparty }.distinct(), records.map { it.raw })

    /**
     * Which of several identical candidates a statement row (or a live copy of statement rows) takes
     * doesn't matter: a statement on one side, live copies on the other, one account.
     */
    private fun interchangeable(r: ParsedRecord, tied: List<Candidate>): Boolean {
        val accounts = tied[0].accounts
        if (!tied.all { it.accounts == accounts }) return false
        if (r.source == Source.STATEMENT) return tied.all { Source.STATEMENT !in it.sources }
        return tied.all { it.sources == setOf(Source.STATEMENT) }
    }

    private fun closest(r: ParsedRecord, list: List<Candidate>): Candidate =
        list.minWith(compareBy<Candidate> { abs(it.timestamp - r.timestamp) }.thenBy { it.txnId })

    private fun isLive(r: ParsedRecord) = r.timeKnown && (r.source == Source.SMS || r.source == Source.NOTIFICATION)

    private fun same(book: AccountBook, a: String, b: String) = if (book.enabled) book.same(a, b) else sameAccount(a, b)

    /** Hard rules: false means [r] cannot be the same payment as [c], whatever else agrees. */
    fun mayBeSame(r: ParsedRecord, c: Candidate, normRef: String?, zone: ZoneId, book: AccountBook = AccountBook.EMPTY): Boolean =
        ruledOut(r, c, normRef, zone, book, firstOnly = true).isEmpty()

    /** The hard rules [r] breaks against [c] (none: they may be one payment). [firstOnly]: stop at the first. */
    fun ruledOut(r: ParsedRecord, c: Candidate, normRef: String?, zone: ZoneId, book: AccountBook, firstOnly: Boolean): List<RuledOut> {
        val out = mutableListOf<RuledOut>()
        /* True: stop here. */
        fun add(x: RuledOut): Boolean { out += x; return firstOnly }
        if (r.amountPaise != c.amountPaise && add(RuledOut.AMOUNT)) return out
        if (r.direction != c.direction && add(RuledOut.DIRECTION)) return out
        // Two copies from the same feed can't be one payment (two SMS, two rows of one statement).
        // Different statement files (a PhonePe statement and a bank statement) are different feeds.
        if (c.records.any { sameFeed(it, r) } && add(RuledOut.SAME_FEED)) return out
        // two different reference numbers of one kind mean two different payments
        val refs = c.refs
        if (normRef != null && refs.isNotEmpty() && normRef !in refs && refs.any { RefFamily.conflicts(normRef, it) } && add(RuledOut.REFERENCE)) return out
        val a = r.accountLast4
        if (a != null && c.accounts.isNotEmpty() && c.accounts.none { same(book, it, a) } && add(RuledOut.ACCOUNT)) return out
        // Exact times more than 30 minutes apart are two payments.
        if (isLive(r) && c.records.any { isLive(it) && abs(it.timestamp - r.timestamp) > FAR_APART_MS } && add(RuledOut.FAR_APART)) return out
        val dt = abs(r.timestamp - c.timestamp)
        if (r.source == Source.STATEMENT || Source.STATEMENT in c.sources) {
            if (abs(dayOf(r.timestamp, zone) - dayOf(c.timestamp, zone)) > 1) add(RuledOut.DAYS)
        } else if (r.source == Source.ORDER || Source.ORDER in c.sources) {
            if (dt > 36 * 3_600_000L) add(RuledOut.ORDER_WINDOW)
        } else if (dt > FAR_APART_MS && RuledOut.FAR_APART !in out) add(RuledOut.FAR_APART)
        return out
    }

    /** The user said these two merchants were different payments of this amount on this day. */
    fun knownDifferent(r: ParsedRecord, c: Candidate, zone: ZoneId, evidence: DuplicateEvidence): Boolean {
        if (evidence.different.isEmpty()) return false
        val n = r.counterparty ?: return false
        val days = listOf(dayOf(r.timestamp, zone), dayOf(c.timestamp, zone))
        val k = evidence.aliases.key(n)
        return c.records.mapNotNull { it.counterparty }.any { other ->
            val p = evidence.different[MerchantPair.Key.of(k, evidence.aliases.key(other))]
            p != null && p.amountPaise == r.amountPaise && p.day in days
        }
    }

    fun nameSimilarity(r: ParsedRecord, c: Candidate, evidence: DuplicateEvidence): Double {
        val n = r.counterparty ?: return 0.0
        return c.records.mapNotNull { it.counterparty }.maxOfOrNull { evidence.aliases.similarity(n, it, evidence.learned) } ?: 0.0
    }

    /** Null when the pair is too weak to merge or ask about. Call after [mayBeSame]. */
    internal fun score(r: ParsedRecord, c: Candidate, zone: ZoneId, book: AccountBook = AccountBook.EMPTY, evidence: DuplicateEvidence): Int? {
        val statementInvolved = r.source == Source.STATEMENT || Source.STATEMENT in c.sources
        val orderInvolved = r.source == Source.ORDER || Source.ORDER in c.sources
        val dt = abs(r.timestamp - c.timestamp)
        var score = 0
        when {
            statementInvolved -> score += if (dayOf(r.timestamp, zone) == dayOf(c.timestamp, zone)) 50 else 40
            orderInvolved -> score += 50
            else -> {
                if (dt > LIVE_WINDOW_MS) return null
                score += 50
                if (dt <= 2 * 60_000L) score += 15
            }
        }
        val a = r.accountLast4
        if (a != null && c.accounts.any { same(book, it, a) }) score += 15
        val nameSim = nameSimilarity(r, c, evidence)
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

    /** Two stored transactions compared by the "Check for duplicates" scan. */
    sealed interface PairVerdict {
        data object Distinct : PairVerdict
        /** Balance-proven: may be merged without asking. */
        data object Proven : PairVerdict
        data class Suspect(val score: Int) : PairVerdict
    }

    /** [b] compared with [a]: every record of [b] has to be compatible with [a]. */
    fun compare(a: Candidate, b: Candidate, zone: ZoneId, book: AccountBook, evidence: DuplicateEvidence): PairVerdict =
        compareExplained(a, b, zone, book, evidence, explain = false).first

    /** [compare] with, for a distinct pair, why. [explain]: collect every reason, not only the first. */
    fun compareExplained(a: Candidate, b: Candidate, zone: ZoneId, book: AccountBook, evidence: DuplicateEvidence,
                         explain: Boolean = true): Pair<PairVerdict, List<RuledOut>> {
        fun distinct(why: List<RuledOut>) = PairVerdict.Distinct to why
        if (a.kind == Kind.FAILED || b.kind == Kind.FAILED || a.records.isEmpty() || b.records.isEmpty()) return distinct(listOf(RuledOut.FAILED))
        var same = false; var chained = false; var different = false; var best = 0
        val sharedRef = a.refs.any { it in b.refs }
        for (r in b.records) {
            val nr = usableRef(r)
            // Every record of both sides has to be compatible.
            val no = ruledOut(r, a, nr, zone, book, firstOnly = !explain)
            if (no.isNotEmpty() && !explain) return distinct(no)
            var direct = BalanceEvidence.direct(r, a, book)
            if (direct == BalanceVerdict.TWO) return distinct(no + RuledOut.BALANCE_TWO)
            if (no.isNotEmpty()) return distinct(if (evidence.chain(r, a) == BalanceVerdict.TWO) no + RuledOut.BALANCE_TWO else no)
            if (direct == BalanceVerdict.SAME && evidence.reversedBetween(r, a)) direct = BalanceVerdict.UNKNOWN
            if (direct == BalanceVerdict.SAME) { same = true; continue }
            when (evidence.chain(r, a)) {
                BalanceVerdict.TWO -> return distinct(listOf(RuledOut.BALANCE_TWO))
                BalanceVerdict.SAME -> chained = true
                BalanceVerdict.UNKNOWN -> {}
            }
            if (knownDifferent(r, a, zone, evidence)) different = true
            best = maxOf(best, score(r, a, zone, book, evidence) ?: 0)
        }
        return when {
            same -> PairVerdict.Proven to emptyList()
            sharedRef -> PairVerdict.Suspect(PROVEN) to emptyList()
            different -> distinct(listOf(RuledOut.SAID_DIFFERENT))
            chained -> PairVerdict.Suspect(maxOf(best, AUTO_MERGE)) to emptyList()
            best >= ASK -> PairVerdict.Suspect(best) to emptyList()
            else -> {
                val named = a.records.any { it.counterparty != null } && b.records.any { it.counterparty != null }
                val unlike = named && b.records.all { nameSimilarity(it, a, evidence) < 0.5 }
                distinct(listOf(if (unlike) RuledOut.DIFFERENT_MERCHANT else RuledOut.NOT_ENOUGH))
            }
        }
    }

    private fun sameFeed(a: ParsedRecord, b: ParsedRecord): Boolean =
        a.source == b.source && (a.source != Source.STATEMENT || a.sender.equals(b.sender, ignoreCase = true))

    /** Same last digits (at least 3): "1234" ~ "XX1234" ~ "234". */
    fun sameAccount(a: String, b: String): Boolean {
        val n = minOf(a.length, b.length, 4)
        return n >= 3 && a.takeLast(n) == b.takeLast(n)
    }

    fun dayOf(ts: Long, zone: ZoneId): Long = Instant.ofEpochMilli(ts).atZone(zone).toLocalDate().toEpochDay()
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
