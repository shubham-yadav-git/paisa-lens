package com.shubhamy.paisalens.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

// On-device AI as a second opinion on pairs the rules can only ask about
// (docs/specs/smarter-duplicates.md §4). It never merges or splits: it orders the questions and
// adds a hint. Only reasons from the fixed list are shown, and only when the records support them.
// Nothing here logs message text. Mirrors ios/PaisaLens/Core/PairJudge.swift and App/AIPairQueue.swift.

/** One side of a pair as the model sees it. Amounts and times come from the records. */
data class PairSide(
    val text: String,
    val amountPaise: Long,
    val timestamp: Long,
    val timeKnown: Boolean,
    val merchant: String?,
    val ref: String?,
)

/** What the model said (fields as generated, not yet checked). [samePayment] / [sameMerchant]: "yes" / "no" / "unsure". */
data class AiPairOpinion(val samePayment: String, val sameMerchant: String, val confidence: Double, val reason: String)

/** The checked opinion. */
data class AiPairHint(val verdict: Verdict, val reason: Reason? = null, val confidence: Double) {
    enum class Verdict { YES, NO, UNSURE }

    enum class Reason(val label: String) {
        SAME_NAME("same merchant name"), LEGAL_NAME("merchant legal name"), SAME_REF("same reference"),
        DIFFERENT_MERCHANT("different merchant"), DIFFERENT_TIME("different time"), GATEWAY_ONLY("gateway only"), UNSURE("unsure"),
    }

    /** The line on the question card; null when the model has nothing to say. */
    val text: String?
        get() {
            val why = reason?.let { " (${it.label})" }.orEmpty()
            return when (verdict) {
                Verdict.YES -> "On-device AI: probably the same payment$why"
                Verdict.NO -> "On-device AI: probably two payments$why"
                Verdict.UNSURE -> null
            }
        }

    /** Likely-same first, likely-different last. */
    val rank: Double
        get() = when (verdict) {
            Verdict.YES -> 1 + confidence
            Verdict.UNSURE -> 0.0
            Verdict.NO -> -1 - confidence
        }

    companion object {
        const val MIN_CONFIDENCE = 0.5

        fun of(o: AiPairOpinion, a: PairSide, b: PairSide, aliases: MerchantAliases = MerchantAliases.shared): AiPairHint {
            var v = when (o.samePayment.lowercase().trim()) { "yes" -> Verdict.YES; "no" -> Verdict.NO; else -> Verdict.UNSURE }
            val c = if (o.confidence.isFinite()) o.confidence.coerceIn(0.0, 1.0) else 0.0
            if (c < MIN_CONFIDENCE) v = Verdict.UNSURE
            val named = a.merchant != null && b.merchant != null
            val claimed = Reason.entries.firstOrNull { it.label == o.reason.lowercase().trim() }
            val supported = when (claimed) {
                // A claim about merchants needs both names, and must agree with the verdict.
                Reason.SAME_NAME, Reason.LEGAL_NAME -> named && v != Verdict.NO
                Reason.DIFFERENT_MERCHANT -> named && v != Verdict.YES
                Reason.SAME_REF -> a.ref != null && a.ref == b.ref
                Reason.DIFFERENT_TIME -> a.timestamp != b.timestamp && v != Verdict.YES
                Reason.GATEWAY_ONLY -> listOfNotNull(a.merchant, b.merchant).any { aliases.identity(it).gatewayOnly }
                Reason.UNSURE, null -> false
            }
            return AiPairHint(v, claimed.takeIf { supported }, c)
        }

        /** Questions in the order to show them: by the hint's rank, otherwise as they were (stable). */
        fun <T> order(list: List<T>, hint: (T) -> AiPairHint?): List<T> = list.sortedByDescending { hint(it)?.rank ?: 0.0 }
    }
}

/** The instruction, the record descriptions and the answer parser for the pair question. */
object AiPairPrompt {
    val INSTRUCTIONS = """
        You see two records from India (bank message, UPI notification or statement row) with the same amount.
        Say whether they describe one payment or two, and whether they name the same merchant
        (a company's legal name and its brand are the same merchant; a payment gateway is not a merchant).
        Answer unsure when the text doesn't show it. confidence is from 0 to 1.
        Answer with one JSON object only, no other text:
        {"samePayment": "yes"|"no"|"unsure", "sameMerchant": "yes"|"no"|"unsure", "confidence": 0.0-1.0,
         "reason": "same merchant name"|"merchant legal name"|"same reference"|"different merchant"|"different time"|"gateway only"|"unsure"}
    """.trimIndent()

    fun describe(s: PairSide, name: String, zone: ZoneId = ZoneId.systemDefault()): String {
        val pattern = if (s.timeKnown) "d MMM yyyy, h:mm a" else "d MMM yyyy"
        val at = Instant.ofEpochMilli(s.timestamp).atZone(zone).format(DateTimeFormatter.ofPattern(pattern, Locale.ENGLISH))
        return "Record $name: ${Amounts.format(s.amountPaise)}, $at\n${s.text}"
    }

    fun prompt(a: PairSide, b: PairSide) = "$INSTRUCTIONS\n${describe(a, "A")}\n${describe(b, "B")}"

    /** Reads the model's answer (tolerates text around the JSON object). Null if there's no object. */
    fun parse(answer: String): AiPairOpinion? {
        val start = answer.indexOf('{'); val end = answer.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return runCatching {
            val o = JSONObject(answer.substring(start, end + 1))
            AiPairOpinion(o.optString("samePayment", "unsure"), o.optString("sameMerchant", "unsure"), o.optDouble("confidence", 0.0), o.optString("reason", "unsure"))
        }.getOrNull()
    }
}

/** An open "Same payment?" question for the model. [key]: the two transactions' record hashes. */
data class PairQuestion(val reviewId: Long, val key: String, val a: PairSide, val b: PairSide)

/**
 * Asks the on-device model about open "Same payment?" questions, one at a time, cancellable.
 * Answers stay in memory, by the two transactions' record hashes; they are not backed up.
 */
class AiPairQueue(private val scope: CoroutineScope, private val aliases: () -> MerchantAliases = { MerchantAliases.shared }) {
    private val _hints = MutableStateFlow<Map<String, AiPairHint>>(emptyMap())
    val hints: StateFlow<Map<String, AiPairHint>> = _hints
    private val _running = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _running

    /** Pairs already asked (also the ones with no answer), and ones the user stopped. */
    private val asked = HashSet<String>()
    private var job: Job? = null
    private var generation = 0
    /** [run] was called while a pass was finishing: look once more. */
    private var again = false
    private var working = false

    /** Starts on the questions not asked yet; a run in progress picks up new ones itself. */
    @Synchronized
    fun run(reader: MessageReader, pending: suspend () -> List<PairQuestion>) {
        if (working) { again = true; return }
        working = true
        again = false
        val g = generation
        job = scope.launch {
            // Set once [done] gave up the slot: a later run may own the flags by the time this one ends.
            var finished = false
            try {
                if (!reader.isAvailable()) return@launch
                while (current(g)) {
                    val n = claim(g, pending())
                    if (n == null) {
                        if (done(g)) { finished = true; break } else continue
                    }
                    val o = try {
                        reader.compare(n.a, n.b)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        null // The error may quote the prompt: nothing is logged.
                    }
                    synchronized(this@AiPairQueue) {
                        if (g == generation && o != null) _hints.update { it + (n.key to AiPairHint.of(o, n.a, n.b, aliases())) }
                    }
                }
            } finally {
                synchronized(this@AiPairQueue) { if (!finished && g == generation) { working = false; _running.value = false } }
            }
        }
    }

    @Synchronized private fun current(g: Int) = g == generation

    @Synchronized private fun claim(g: Int, list: List<PairQuestion>): PairQuestion? =
        if (g != generation) null else list.firstOrNull { it.key !in asked }?.also { asked += it.key; _running.value = true }

    /** Nothing left to ask: true to stop, false when [run] was called meanwhile. */
    @Synchronized private fun done(g: Int): Boolean {
        if (g != generation) return true
        if (again) { again = false; return false }
        working = false
        _running.value = false
        return true
    }

    /** Asks about one pair that has no question yet. Answered pairs aren't asked again. */
    suspend fun ask(q: PairQuestion, reader: MessageReader) {
        val g = synchronized(this) { if (q.key in asked) return else { asked += q.key; generation } }
        try {
            if (!reader.isAvailable()) { synchronized(this) { asked -= q.key }; return }
            val o = reader.compare(q.a, q.b)
            synchronized(this) { if (g == generation && o != null) _hints.update { it + (q.key to AiPairHint.of(o, q.a, q.b, aliases())) } }
        } catch (e: CancellationException) {
            // The sheet closed mid-request: ask again next time.
            synchronized(this) { asked -= q.key }
            throw e
        } catch (_: Throwable) {
            // The error may quote the prompt: nothing is logged.
        }
    }

    /** Tests: waits for the run to finish. */
    suspend fun await() { synchronized(this) { job }?.join() }

    @Synchronized
    fun cancel() {
        generation++
        job?.cancel()
        job = null
        working = false
        again = false
        _running.value = false
    }

    /** Wipe / restore / toggle off. */
    @Synchronized
    fun reset() {
        cancel()
        _hints.value = emptyMap()
        asked.clear()
    }
}
