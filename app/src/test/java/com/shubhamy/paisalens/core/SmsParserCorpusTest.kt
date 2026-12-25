package com.shubhamy.paisalens.core

import org.json.JSONObject
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * Runs every case in testdata/sms-corpus.json (shared with the iOS tests) and reports
 * all mismatches at once.
 */
class SmsParserCorpusTest {

    private fun corpus(): File {
        var dir: File? = File("").absoluteFile
        while (dir != null) {
            val f = File(dir, "testdata/sms-corpus.json")
            if (f.exists()) return f
            dir = dir.parentFile
        }
        error("testdata/sms-corpus.json not found")
    }

    @Test fun corpus_matches() {
        val cases = JSONObject(corpus().readText()).getJSONArray("cases")
        val problems = mutableListOf<String>()
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val id = c.getString("id")
            val r = SmsParser.parse(c.getString("sender"), c.getString("body"), 1_766_550_000_000L)
            if (c.isNull("expect")) {
                if (r is SmsParser.Result.Parsed) problems += "$id: expected no transaction, got ${r.record.direction} ${r.record.amountPaise} ${r.record.kind}"
                continue
            }
            val e = c.getJSONObject("expect")
            if (r !is SmsParser.Result.Parsed) { problems += "$id: not parsed ($r)"; continue }
            val p = r.record
            fun check(name: String, want: Any?, got: Any?) { if (want != got) problems += "$id: $name want=$want got=$got" }
            check("dir", e.getString("dir"), p.direction.name)
            check("amount", Amounts.toPaise(e.getString("amount")), p.amountPaise)
            if (e.has("last4")) check("last4", e.getString("last4"), p.accountLast4)
            if (e.has("kind")) check("kind", e.getString("kind"), p.kind.name)
            if (e.has("channel")) check("channel", e.getString("channel"), p.channel.name)
            if (e.has("ref")) check("ref", if (e.isNull("ref")) null else e.getString("ref"), p.ref)
            if (e.has("balance")) check("balance", if (e.isNull("balance")) null else Amounts.toPaise(e.getString("balance")), p.balancePaise)
            if (e.has("cp") && e.isNull("cp")) { if (p.counterparty != null) problems += "$id: cp want=null got=${p.counterparty}" }
            else if (e.has("cp")) {
                val want = e.getString("cp").lowercase()
                if (p.counterparty?.lowercase()?.contains(want) != true) problems += "$id: cp want~=$want got=${p.counterparty}"
            }
        }
        if (problems.isNotEmpty()) fail("${problems.size} corpus mismatches:\n" + problems.joinToString("\n"))
    }
}
