package com.shubhamy.paisalens.core

/**
 * Remembers a deleted *payment*, not just its messages, so a copy of it arriving later from a
 * different source (its row in next month's statement, an email receipt) is skipped too.
 *
 * Stored as a key in the existing `deleted_hashes` table (no schema change, carried by backups).
 * Same text format on Android and iOS:
 *   pay~1|<amountPaise>|<DIRECTION>|<KIND>|<txnTimestamp>|<rec>;<rec>...
 *   rec = <SOURCE>,<timestamp>,<ref>,<accountLast4>,<counterparty as UTF-8 hex>,<timeKnown 1|0>
 * The amount comes first so ingest can range-scan only the deleted payments with that amount.
 */
object DeletedPayments {
    const val PREFIX = "pay~1|"

    /** Range [lo, hi) of keys for one amount ('}' sorts right after '|'). */
    fun range(amountPaise: Long): Pair<String, String> = "$PREFIX$amountPaise|" to "$PREFIX$amountPaise}"

    fun encode(amountPaise: Long, direction: Direction, kind: Kind, timestamp: Long, records: List<ParsedRecord>): String? {
        val recs = records.filter { it.source != Source.MANUAL }.take(8)
        if (recs.isEmpty()) return null
        val body = recs.joinToString(";") { r ->
            listOf(r.source.name, r.timestamp.toString(), clean(r.ref), clean(r.accountLast4),
                r.counterparty.orEmpty().toByteArray().joinToString("") { "%02x".format(it) }, "1").joinToString(",")
        }
        return "$PREFIX$amountPaise|${direction.name}|${kind.name}|$timestamp|$body"
    }

    /** A ghost candidate for [Matcher.decide]; null when the key is not one of ours or is malformed. */
    fun decode(key: String, ghostId: Long): Matcher.Candidate? = runCatching {
        if (!key.startsWith(PREFIX)) return null
        val parts = key.removePrefix(PREFIX).split("|", limit = 5)
        if (parts.size != 5) return null
        val amount = parts[0].toLong()
        val dir = Direction.valueOf(parts[1])
        val kind = Kind.valueOf(parts[2])
        val ts = parts[3].toLong()
        val recs = parts[4].split(";").map { rec ->
            val f = rec.split(",")
            val cp = f[4].chunked(2).map { it.toInt(16).toByte() }.toByteArray().toString(Charsets.UTF_8)
            ParsedRecord(source = Source.valueOf(f[0]), sender = "", timestamp = f[1].toLong(), amountPaise = amount,
                direction = dir, kind = kind, ref = f[2].ifEmpty { null }, accountLast4 = f[3].ifEmpty { null },
                counterparty = cp.ifEmpty { null }, rawHash = "", raw = "")
        }
        Matcher.Candidate(ghostId, amount, dir, kind, ts, recs)
    }.getOrNull()

    /** True when [record] is a copy of one of the deleted payments (a certain match, not a maybe). */
    fun matches(record: ParsedRecord, ghosts: List<Matcher.Candidate>, zone: java.time.ZoneId = java.time.ZoneId.systemDefault(),
                learned: Set<MerchantPair.Key> = emptySet(), aliases: MerchantAliases = MerchantAliases.shared): Boolean {
        if (ghosts.isEmpty()) return false
        val evidence = DuplicateEvidence(aliases = aliases, learned = learned, pairOneToOne = false)
        return when (Matcher.decide(record, ghosts, zone, evidence = evidence)) {
            Matcher.Decision.Duplicate, is Matcher.Decision.Merge -> true
            else -> false
        }
    }

    private fun clean(s: String?) = s.orEmpty().filter { it != ',' && it != ';' && it != '|' }
}
