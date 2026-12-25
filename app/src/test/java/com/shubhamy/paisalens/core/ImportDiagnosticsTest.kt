package com.shubhamy.paisalens.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.ZoneId

class ImportDiagnosticsTest {
    private val dir: File by lazy {
        var d: File? = File("").absoluteFile
        while (d != null && !File(d, "testdata/gpay/expected.json").exists()) d = d.parentFile
        File(d!!, "testdata/gpay")
    }
    private fun parse(name: String) = PdfStatementParser.parse("gpay.pdf", File(dir, "$name.txt").readText(), null, ZoneId.of("Asia/Kolkata"))

    @Test fun maskedReportMatchesTheSharedVector() {
        val v = JSONObject(File(dir, "layout-report.json").readText())
        val skipped = v.getJSONObject("skipped").let { o -> o.keys().asSequence().associateWith { o.getInt(it) } }
        assertEquals(v.getString("expected"),
            LayoutReport.build(v.getString("input"), v.getInt("pages"), v.getString("reader"), v.getInt("rows"), skipped, v.getString("totals")))
    }

    @Test fun reportKeepsNoNameNumberOrId() {
        for (f in dir.listFiles { f -> f.extension == "txt" }!!) {
            val body = LayoutReport.of(f.readText(), 1, parse(f.nameWithoutExtension)).substringAfter("---")
            assertFalse(f.name, body.any { it in '0'..'8' })
            for (word in listOf("RAVI", "KUMAR", "ASHA", "SINGH", "example", "Kotak", "SHOP", "रवि")) assertFalse("${f.name} $word", body.contains(word, ignoreCase = true))
        }
    }

    @Test fun messagesSayWhatWentWrong() {
        assertNull(ImportNotice.message(parse("totals-match")))
        assertEquals("Read 1 of about 2 payments; 1 couldn't be read — see skipped lines.", ImportNotice.message(parse("unreadable")))
        assertEquals("The payments read add up to ₹2,000 sent, but the statement says ₹2,500 sent.", ImportNotice.message(parse("totals-mismatch")))
        assertEquals("No completed payments to import. 1 failed or pending payment was not imported.", ImportNotice.message(parse("all-failed")))
        assertEquals(ImportNotice.NOT_ENGLISH, ImportNotice.message(parse("hindi")))
        assertTrue(ImportNotice.needsReport(parse("unreadable")))
        assertFalse(ImportNotice.needsReport(parse("totals-match")))
    }
}
