package com.shubhamy.paisalens.core

import kotlin.math.abs

// Duplicate evidence beyond amount and time (docs/specs/smarter-duplicates.md). Pure and exact:
// the matcher asks, the repository supplies what only the whole history knows.
// Mirrors ios/PaisaLens/Core/Duplicates.swift.

/**
 * Reference numbers of different kinds say nothing about each other: UPI RRN / UTR (9–12 digits
 * once leading zeros are dropped), PhonePe transaction ID (T + digits), card authorisation code
 * (6 characters). [OTHER]: anything else.
 */
enum class RefFamily {
    RRN, PHONEPE, AUTH, OTHER;

    companion object {
        private val PHONEPE_ID = Regex("""T\d{15,}""")
        private val RRN_ID = Regex("""\d{9,12}""")
        private val AUTH_CODE = Regex("""(?=[A-Z0-9]*\d)[A-Z0-9]{6}""")

        /** [ref] already normalised ([Matcher.normRef]). */
        fun of(ref: String): RefFamily = when {
            PHONEPE_ID.matches(ref) -> PHONEPE
            RRN_ID.matches(ref) -> RRN
            AUTH_CODE.matches(ref) -> AUTH
            else -> OTHER
        }

        /** True when two differing references prove two payments: the same kind, or a kind we don't recognise. */
        fun conflicts(a: String, b: String): Boolean {
            if (a == b) return false
            val x = of(a); val y = of(b)
            return x == y || x == OTHER || y == OTHER
        }
    }
}

/** What account balances say about two records of the same amount and direction. */
enum class BalanceVerdict {
    /** The same balance after the movement, or the balance chain moved once: one payment. */
    SAME,
    /** Balances differ by exactly the amount, or the chain moved twice: two payments. */
    TWO,
    UNKNOWN,
}

/** Everything the matcher may consult besides the records themselves. */
class DuplicateEvidence(
    val aliases: MerchantAliases = MerchantAliases.shared,
    /** Pairs the user confirmed are one merchant. */
    val learned: Set<MerchantPair.Key> = emptySet(),
    /** Pairs the user said were not the same payment (for that amount and day). */
    val different: Map<MerchantPair.Key, MerchantPair> = emptyMap(),
    /** The account's balance chain around a record and a candidate (the repository knows it). */
    val chain: (ParsedRecord, Matcher.Candidate) -> BalanceVerdict = { _, _ -> BalanceVerdict.UNKNOWN },
    /** The same amount went back the other way between the two: equal balances prove nothing. */
    val reversedBetween: (ParsedRecord, Matcher.Candidate) -> Boolean = { _, _ -> false },
    /**
     * Pick the closest of several identical copies (the count check). Off for deleted-payment
     * ghosts: they are never used up, so one would swallow every identical row.
     */
    val pairOneToOne: Boolean = true,
)

object BalanceEvidence {
    /** Balances printed by the two sides, on the same account (linked cards included). */
    fun direct(r: ParsedRecord, c: Matcher.Candidate, book: AccountBook): BalanceVerdict {
        val b = r.balancePaise ?: return BalanceVerdict.UNKNOWN
        val a = r.accountLast4 ?: return BalanceVerdict.UNKNOWN
        var same = false
        for (o in c.records) {
            val ob = o.balancePaise ?: continue
            val oa = o.accountLast4 ?: continue
            if (!book.same(a, oa)) continue
            if (abs(ob - b) == r.amountPaise) return BalanceVerdict.TWO
            if (ob == b) same = true
        }
        return if (same) BalanceVerdict.SAME else BalanceVerdict.UNKNOWN
    }

    /**
     * [before] / [after]: balances reported either side of the pair. [otherNet]: every other known
     * movement on the account in between (credits − debits).
     */
    fun chain(before: Long, after: Long, otherNet: Long, amountPaise: Long, direction: Direction): BalanceVerdict {
        val moved = (after - before) - otherNet
        val mine = if (direction == Direction.DEBIT) -moved else moved
        return when (mine) {
            amountPaise -> BalanceVerdict.SAME
            2 * amountPaise -> BalanceVerdict.TWO
            else -> BalanceVerdict.UNKNOWN
        }
    }
}
