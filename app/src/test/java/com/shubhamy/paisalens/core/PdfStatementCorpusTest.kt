package com.shubhamy.paisalens.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.Instant
import java.time.ZoneId

/** testdata/pdf-statements.json: each popular Indian bank's statement layout (shared with iOS). */
class PdfStatementCorpusTest {
    private val zone = ZoneId.of("Asia/Kolkata")

    private fun corpus(): JSONObject {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "testdata/pdf-statements.json").exists()) dir = dir.parentFile
        return JSONObject(File(dir!!, "testdata/pdf-statements.json").readText())
    }

    @Test fun everyBankLayoutImportsCorrectly() {
        val cases = corpus().getJSONArray("cases")
        val failures = mutableListOf<String>()
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val bank = c.getString("bank")
            val rep = PdfStatementParser.parse("$bank.pdf", c.getString("text"), "1234", zone)
            val exp = c.getJSONArray("expected")
            val got = rep.records.map {
                "${Instant.ofEpochMilli(it.timestamp).atZone(zone).toLocalDate()} ${it.amountPaise} ${it.direction}"
            }
            val want = (0 until exp.length()).map { j ->
                val e = exp.getJSONObject(j); "${e.getString("date")} ${e.getLong("amountPaise")} ${e.getString("direction")}"
            }
            if (got != want) failures += "$bank:\n  want $want\n  got  $got"
            else {
                for (j in 0 until exp.length()) {
                    val kw = exp.getJSONObject(j).getString("descContains")
                    if (!rep.records[j].raw.contains(kw, ignoreCase = true)) failures += "$bank: row ${j + 1} lost its narration ($kw)"
                }
                if (rep.skippedRows != c.getInt("skipped")) failures += "$bank: skipped ${rep.skippedRows}, want ${c.getInt("skipped")}"
            }
        }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
        assertEquals(13, cases.length())
    }
}
