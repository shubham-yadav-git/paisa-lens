package com.shubhamy.paisalens.core

import org.json.JSONObject
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * Runs every case in testdata/notification-names.json (bank email and UPI app notifications, shared
 * with iOS) and reports all mismatches at once, with the names found / wrong / missed.
 */
class NotificationNamesCorpusTest {

    /** Cases the parsers don't meet on purpose; they must still fail, so the list can't go stale. */
    private val knownGaps = mapOf(
        "e-sbi-dc-table" to "amount has no currency marker",
        "e-union-list" to "amount has no currency marker",
        "e-sbicard-emandate" to "e-mandate messages are ignored, as for SMS",
        "e-trunc-axis-after-label" to "cut before the name, and nothing left in the body says it's a bank",
    )

    private fun corpus(): File = generateSequence(File("").absoluteFile) { it.parentFile }
        .map { File(it, "testdata/notification-names.json") }.first { it.exists() }

    private fun JSONObject.textOrNull(k: String) = if (!has(k) || isNull(k)) null else getString(k)
    private fun norm(s: String) = s.trim().replace(Regex("""\s+"""), " ").lowercase()

    @Test fun corpus_matches() = run(subjectInBody = false)

    /** A mail app's big text is "subject\nbody", so the listener's body starts with the subject. */
    @Test fun corpus_matches_as_the_listener_passes_it() = run(subjectInBody = true)

    private fun run(subjectInBody: Boolean) {
        val cases = JSONObject(corpus().readText()).getJSONArray("cases")
        val problems = mutableListOf<String>()
        var named = 0; var found = 0; var wrong = 0; var missed = 0
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val id = c.getString("id")
            val subject = c.textOrNull("subject")
            val body = if (subjectInBody && c.getString("type") == "email" && subject != null) "$subject\n${c.getString("body")}" else c.getString("body")
            val p = if (c.getString("type") == "email") EmailParser.parse(c.getString("sender"), subject, body, 1_766_550_000_000L)
                else NotificationParser.parse(c.getString("package"), c.textOrNull("title"), body, 1_766_550_000_000L)
            val e = c.optJSONObject("expect")
            if (e == null) {
                if (p != null) problems += "$id: expected no transaction, got ${p.direction} ${p.amountPaise} ${p.counterparty}"
                continue
            }
            val want = e.textOrNull("cp")
            val ok = listOfNotNull(want) + (e.optJSONArray("also")?.let { a -> List(a.length()) { a.getString(it) } } ?: emptyList())
            if (want != null) named++
            if (p == null) { problems += "$id: no record"; if (want != null) missed++; continue }
            if (p.direction.name != e.getString("dir")) problems += "$id: dir want=${e.getString("dir")} got=${p.direction}"
            if (p.amountPaise != Amounts.toPaise(e.getString("amount"))) problems += "$id: amount want=${e.getString("amount")} got=${p.amountPaise}"
            val got = p.counterparty
            when {
                got == null -> if (want != null) { missed++; problems += "$id: missed $want" }
                ok.any { norm(it) == norm(got) } -> found++
                else -> { wrong++; problems += "$id: cp want=$want got=$got" }
            }
        }
        // With the subject in the body there is something left to say it's a bank, so that one is read.
        val gaps = if (subjectInBody) knownGaps - "e-trunc-axis-after-label" else knownGaps
        val gapped = problems.map { it.substringBefore(':') }.toSet()
        problems.removeAll { it.substringBefore(':') in gaps }
        val ids = List(cases.length()) { cases.getJSONObject(it).getString("id") }
        (gaps.keys - gapped).filter { it in ids }.forEach { problems += "$it: passes now, drop it from knownGaps" }
        println("notification-names (subjectInBody=$subjectInBody): cases=${cases.length()} named=$named found=$found wrong=$wrong missed=$missed")
        if (problems.isNotEmpty()) fail("${problems.size} corpus mismatches (found=$found/$named wrong=$wrong missed=$missed):\n" + problems.joinToString("\n"))
    }
}
