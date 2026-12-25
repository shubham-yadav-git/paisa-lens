package com.shubhamy.paisalens.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** testdata/gpay/: one statement per variation, with the rows expected of both apps. */
class GooglePayVariationsTest {
    private val zone = ZoneId.of("Asia/Kolkata")
    private val dir: File by lazy {
        var d: File? = File("").absoluteFile
        while (d != null && !File(d, "testdata/gpay/expected.json").exists()) d = d.parentFile
        File(d!!, "testdata")
    }
    private val expected by lazy { JSONObject(File(dir, "gpay/expected.json").readText()) }
    private val cases by lazy { expected.getJSONObject("cases").let { c -> c.keys().asSequence().sorted().associateWith { c.getJSONObject(it) } } }

    private fun text(name: String) = File(dir, "gpay/$name.txt").readText()
    private fun parse(text: String) = PdfStatementParser.parse("gpay.pdf", text, null, zone)
    private fun JSONObject.str(k: String): String? = if (isNull(k)) null else getString(k)
    private fun JSONObject.long(k: String): Long? = if (isNull(k)) null else getLong(k)
    private fun whenOf(r: ParsedRecord) = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").format(Instant.ofEpochMilli(r.timestamp).atZone(zone))

    @Test fun everyVariationReadsAsExpected() {
        val failures = mutableListOf<String>()
        for ((name, c) in cases) {
            val r = parse(text(name))
            val gpay = c.getString("reader") == "gpay"
            fun check(what: String, want: Any?, got: Any?) { if (want != got) failures += "$name: $what want <$want> got <$got>" }
            check("reader", c.getString("reader"), r.reader)
            check("skipped", c.getInt("skipped"), r.skippedRows)
            check("skippedStatus", c.getInt("skippedStatus"), r.skippedStatus)
            check("expectedSent", c.long("expectedSent"), r.expectedSentPaise)
            check("expectedReceived", c.long("expectedReceived"), r.expectedReceivedPaise)
            check("mismatch", c.getBoolean("mismatch"), r.sumMismatch)
            check("notEnglish", c.getBoolean("notEnglish"), r.notEnglish)
            val rows = c.getJSONArray("rows")
            check("rows", rows.length(), r.records.size)
            if (rows.length() != r.records.size) { r.records.forEach { failures += "    ${it.raw} | ${it.counterparty}" }; r.skippedLines.forEach { failures += "    skipped: $it" }; continue }
            for (i in 0 until rows.length()) {
                val w = rows.getJSONObject(i); val g = r.records[i]
                val whenText = w.getString("when")
                check("row $i when", if (whenText.length == 10) "$whenText 12:00" else whenText, whenOf(g))
                check("row $i amount", w.getLong("amountPaise"), g.amountPaise)
                check("row $i direction", w.getString("direction"), g.direction.name)
                if (gpay || c.getString("reader") == "phonepe") {
                    check("row $i counterparty", w.str("counterparty"), g.counterparty)
                    check("row $i account", w.str("accountLast4"), g.accountLast4)
                    check("row $i ref", w.str("ref"), g.ref)
                    check("row $i kind", w.getString("kind"), g.kind.name)
                }
                w.str("raw")?.let { check("row $i raw", it, g.raw) }
                w.str("rawHash")?.let { check("row $i rawHash", it, g.rawHash) }
            }
        }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
        assertTrue(cases.size >= 20)
    }

    @Test fun rowsImportedBeforeKeepTheirHash() {
        val pinned = expected.getJSONArray("pinned")
        for (name in listOf("gpay-statement.txt", "gpay-statement-regrouped.txt")) {
            val r = parse(File(dir, name).readText())
            assertEquals(pinned.length(), r.records.size)
            assertEquals(name, 2_450_50L, r.expectedSentPaise)
            assertEquals(name, 5_000_00L, r.expectedReceivedPaise)
            assertEquals(name, false, r.sumMismatch)
            for (i in 0 until pinned.length()) {
                assertEquals(pinned.getJSONObject(i).getString("raw"), r.records[i].raw)
                assertEquals(pinned.getJSONObject(i).getString("rawHash"), r.records[i].rawHash)
            }
        }
    }

    // ---- the same statement, mangled ----

    private fun same(label: String, want: StatementImporter.Report, got: StatementImporter.Report) {
        fun rows(r: StatementImporter.Report) = r.records.map { "${it.raw}|${it.rawHash}|${it.counterparty}|${it.accountLast4}|${it.ref}|${it.kind}|${it.channel}" }
        assertEquals(label, rows(want), rows(got))
        assertEquals(label, want.skippedRows, got.skippedRows)
        assertEquals(label, want.skippedStatus, got.skippedStatus)
        assertEquals(label, want.expectedSentPaise, got.expectedSentPaise)
        assertEquals(label, want.expectedReceivedPaise, got.expectedReceivedPaise)
    }

    private val gpayCases get() = cases.filter { it.value.getString("reader") == "gpay" }.keys

    @Test fun oddSpacesAndInvisibleCharactersChangeNothing() {
        var seed = 7L
        fun next(n: Int): Int { seed = (seed * 1103515245 + 12345) % 2147483648; return ((seed shr 16) % n).toInt() }
        val spaces = listOf(" ", "  ", "\t", "\u00A0", "\u202F", " \u200B", " \u00A0 ")
        val invisible = listOf("\u200B", "\u200D", "\u00AD", "\uFEFF", "\u2060")
        for (name in gpayCases) repeat(5) {
            val mangled = buildString {
                for (ch in text(name)) {
                    if (ch == ' ') append(spaces[next(spaces.size)]) else append(ch)
                    if (ch != '\n' && next(12) == 0) append(invisible[next(invisible.size)])
                    if (ch == '\n' && next(6) == 0) append(" \u00A0\n")
                }
            }.let { if (next(2) == 0) it.replace("\n", "\r\n") else it }
            same("$name #$it", parse(text(name)), parse(mangled))
        }
    }

    @Test fun aPageBreakAnywhereChangesNothing() {
        val furniture = listOf("Page 1 of 2", "Transaction statement", "9000000000, someone@example.com", "Date & time Transaction details Amount")
        var tried = 0
        for (name in gpayCases) {
            val lines = text(name).split("\n")
            val first = lines.indexOfFirst { Regex("^([0-9]{1,2}:[0-9]{2}.*)?[0-9]{2} ?[A-Z][a-z]{2},? ?[0-9]{4}(?! ?-).*").matches(it) }
            if (first < 0) continue
            val want = parse(text(name))
            for (i in first + 1 until lines.size) {
                same("$name @$i", want, parse((lines.take(i) + furniture + lines.drop(i)).joinToString("\n")))
                tried++
            }
        }
        assertTrue("$tried", tried > 300)
    }

    @Test fun neverReadsABankOrPhonePeStatement() {
        val corpus = JSONObject(File(dir, "pdf-statements.json").readText()).getJSONArray("cases")
        for (i in 0 until corpus.length()) {
            val c = corpus.getJSONObject(i)
            assertEquals(c.getString("bank"), "bank", PdfStatementParser.parse("s.pdf", c.getString("text"), "1234", zone).reader)
        }
    }
}
