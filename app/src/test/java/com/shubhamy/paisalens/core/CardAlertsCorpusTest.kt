package com.shubhamy.paisalens.core

import org.json.JSONObject
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.time.LocalDate

/**
 * Runs every case in testdata/card-sms.json (shared with the iOS tests) and reports
 * all mismatches at once.
 */
class CardAlertsCorpusTest {

    private fun corpus(): File {
        var dir: File? = File("").absoluteFile
        while (dir != null) {
            val f = File(dir, "testdata/card-sms.json")
            if (f.exists()) return f
            dir = dir.parentFile
        }
        error("testdata/card-sms.json not found")
    }

    @Test fun corpus_matches() {
        val cases = JSONObject(corpus().readText()).getJSONArray("cases")
        val problems = mutableListOf<String>()
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val id = c.getString("id")
            val r = CardAlerts.parse(c.getString("sender"), c.getString("body"), 1_766_550_000_000L)
            if (c.isNull("expect")) {
                if (r != null) problems += "$id: expected no card event, got $r"
                continue
            }
            val e = c.getJSONObject("expect")
            if (r == null) { problems += "$id: not parsed"; continue }
            fun check(name: String, want: Any?, got: Any?) { if (want != got) problems += "$id: $name want=$want got=$got" }
            check("type", e.getString("type"), r.type.name)
            check("card", e.getString("card"), r.cardLast4)
            check("issuer", e.getString("issuer"), r.issuer)
            when (r.type) {
                CardEventType.STATEMENT -> {
                    check("totalDue", Amounts.toPaise(e.getString("totalDue")), r.amountPaise)
                    if (e.has("minDue")) check("minDue", Amounts.toPaise(e.getString("minDue")), r.minDuePaise)
                    if (e.has("dueDate")) check("dueDate", if (e.isNull("dueDate")) null else LocalDate.parse(e.getString("dueDate")), r.dueDate)
                }
                CardEventType.LIMIT -> check("availableLimit", Amounts.toPaise(e.getString("availableLimit")), r.amountPaise)
                CardEventType.CREDIT_LIMIT -> check("creditLimit", Amounts.toPaise(e.getString("creditLimit")), r.amountPaise)
            }
        }
        if (problems.isNotEmpty()) fail("${problems.size} corpus mismatches:\n" + problems.joinToString("\n"))
    }
}
