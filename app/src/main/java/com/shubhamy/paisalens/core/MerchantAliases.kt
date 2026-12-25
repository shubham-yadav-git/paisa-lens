package com.shubhamy.paisalens.core

import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * Merchant identity (docs/specs/smarter-duplicates.md §2): brand ↔ legal names ↔ UPI handles, and
 * payment gateways, which are not merchants. The data is testdata/merchant-aliases.json, shared with
 * iOS and copied into the app's assets at build time; its format is documented in the spec.
 * Mirrors ios/PaisaLens/Core/MerchantAliases.swift.
 */
class MerchantAliases private constructor(json: JSONObject?) {
    constructor() : this(null as JSONObject?)

    class Brand(val brand: String, val names: List<String>, val prefixes: List<String>, val upi: List<String>)

    /** What one counterparty string says about the merchant. */
    class Identity(
        /** Only a payment gateway: neither a match nor a mismatch. */
        val gatewayOnly: Boolean,
        val brand: String?,
        /** The name without gateway words, for the plain similarity. */
        val name: String,
    )

    private val noise: Set<String> = json?.getJSONArray("noise").strings().toSet()
    val brands: List<Brand> = json?.getJSONArray("brands").let { a ->
        if (a == null) emptyList() else (0 until a.length()).map { i ->
            val o = a.getJSONObject(i)
            Brand(o.getString("brand"), o.getJSONArray("names").strings(), o.getJSONArray("prefixes").strings(), o.getJSONArray("upi").strings())
        }
    }
    private val exact = HashMap<String, String>()
    private val prefixes: List<Pair<List<String>, String>>
    private val handles: List<Pair<String, String>>
    private val gatewayPhrases: List<List<String>>
    private val filler: Set<String> = json?.getJSONObject("gateways")?.getJSONArray("filler").strings().toSet()
    private val memo = ConcurrentHashMap<String, Identity>()

    init {
        val p = mutableListOf<Pair<List<String>, String>>()
        val h = mutableListOf<Pair<String, String>>()
        for (b in brands) {
            for (n in b.names) exact[tokens(n).joinToString(" ")] = b.brand
            for (x in b.prefixes) {
                val t = tokens(x)
                if (t.isNotEmpty()) { p += t to b.brand; exact[t.joinToString(" ")] = b.brand }
            }
            for (x in b.upi) h += x.lowercase() to b.brand
        }
        // Longest first, so the most specific phrase decides.
        prefixes = p.sortedByDescending { it.first.size }
        handles = h.sortedByDescending { it.first.length }
        gatewayPhrases = json?.getJSONObject("gateways")?.getJSONArray("names").strings().map(::tokens).filter { it.isNotEmpty() }.sortedByDescending { it.size }
    }

    val isEmpty: Boolean get() = exact.isEmpty()

    /** Lower-case words of letters and digits, without company-suffix noise. */
    fun tokens(s: String): List<String> = s.lowercase().split(NOT_WORD).filter { it.isNotEmpty() && it !in noise }

    fun identity(raw: String): Identity = memo.getOrPut(raw) { read(raw) }

    private fun read(raw: String): Identity {
        var name = raw
        // A UPI ID: the part before "@" is the handle.
        var local = raw.lowercase().trim()
        val isHandle = '@' in local
        if (isHandle) local = local.substringBefore('@')
        var t = tokens(local)
        var gateway = false
        val rest = t.toMutableList()
        for (phrase in gatewayPhrases) {
            var i = 0
            while (i + phrase.size <= rest.size) {
                if (rest.subList(i, i + phrase.size) == phrase) { rest.subList(i, i + phrase.size).clear(); gateway = true } else i++
            }
        }
        if (gateway) {
            if (rest.all { it in filler }) return Identity(true, null, name)
            t = rest
            name = rest.joinToString(" ")
        }
        if (isHandle && !gateway) {
            // The stem itself, or followed by digits or a separator: "swiggy8@ybl", "zomato-order@hdfc".
            for ((stem, brand) in handles) {
                if (!local.startsWith(stem)) continue
                val tail = local.substring(stem.length)
                if (tail.isEmpty() || tail[0] in "._-" || tail.all(Char::isDigit)) return Identity(false, brand, name)
            }
        }
        exact[t.joinToString(" ")]?.let { return Identity(false, it, name) }
        val brand = prefixes.firstOrNull { t.size >= it.first.size && t.subList(0, it.first.size) == it.first }?.second
        return Identity(false, brand, name)
    }

    /**
     * The key learned pairs are stored under: the name's words (a UPI ID's handle) without company
     * suffixes, letters a–z only. Unlike [Similarity.key] it keeps words such as "retail", so
     * "SS Retail" and "SS Services" stay two merchants.
     */
    fun key(name: String): String = tokens(name.lowercase().substringBefore('@')).joinToString("").filter { it in 'a'..'z' }

    /** 0–1, like [Similarity.merchant], but knowing brands, gateways and the pairs the user confirmed. */
    fun similarity(a: String, b: String, learned: Set<MerchantPair.Key> = emptySet()): Double {
        val x = identity(a); val y = identity(b)
        if (x.gatewayOnly || y.gatewayOnly) return 0.0
        if (x.brand != null && x.brand == y.brand) return 1.0
        if (learned.isNotEmpty() && MerchantPair.Key.of(key(a), key(b)) in learned) return 1.0
        return Similarity.merchant(x.name, y.name)
    }

    /**
     * The keys worth remembering for two names the user called the same (or different) payment:
     * null for empty or equal keys, a gateway, or names the table already knows as one brand.
     */
    fun pairKey(a: String, b: String): MerchantPair.Key? {
        val x = identity(a); val y = identity(b)
        val ka = key(a); val kb = key(b)
        if (x.gatewayOnly || y.gatewayOnly || ka.length < 3 || kb.length < 3 || ka == kb) return null
        if (x.brand != null && x.brand == y.brand) return null
        return MerchantPair.Key.of(ka, kb)
    }

    companion object {
        const val FILE_NAME = "merchant-aliases.json"
        private val NOT_WORD = Regex("""[^\p{L}\p{N}]+""")
        private val NUMBERED = Regex("""\d{4}""")

        /** Loaded from the app's asset in Application.onCreate; empty until then. */
        @Volatile var shared: MerchantAliases = MerchantAliases()

        fun parse(json: String) = MerchantAliases(JSONObject(json))

        /** Four or more digits in a row: a QR code, terminal or order number. */
        fun hasNumber(name: String) = NUMBERED.containsMatchIn(name)

        private fun JSONArray?.strings(): List<String> = if (this == null) emptyList() else (0 until length()).map { getString(it) }
    }
}

/** A row of `merchant_aliases`: two merchant keys the user said are one ([same]) or are not. */
data class MerchantPair(
    val a: String,
    val b: String,
    val createdAt: Long,
    val same: Boolean = true,
    /** Known-different pairs only: the amount and day the user answered about. */
    val amountPaise: Long = 0,
    val day: Long = 0,
) {
    /** `a < b`. */
    data class Key(val a: String, val b: String) {
        companion object {
            fun of(x: String, y: String) = if (x <= y) Key(x, y) else Key(y, x)
        }
    }

    val key get() = Key.of(a, b)
}
