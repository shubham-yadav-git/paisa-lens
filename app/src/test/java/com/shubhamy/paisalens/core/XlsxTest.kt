package com.shubhamy.paisalens.core

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.math.BigDecimal
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** .xlsx files are built here entry by entry, the way Excel / Paytm lay them out. */
class XlsxTest {
    private val zone = ZoneId.of("Asia/Kolkata")
    private fun ts(y: Int, m: Int, d: Int) = ZonedDateTime.of(y, m, d, 12, 0, 0, 0, zone).toInstant().toEpochMilli()

    private fun zip(entries: Map<String, String>): ByteArray {
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { z ->
            for ((name, body) in entries) { z.putNextEntry(ZipEntry(name)); z.write(body.toByteArray()); z.closeEntry() }
        }
        return bos.toByteArray()
    }

    private val NS = """xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships""""

    private fun workbook(vararg sheets: String) = mapOf(
        "[Content_Types].xml" to """<?xml version="1.0"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"/>""",
        "xl/workbook.xml" to """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><workbook $NS><sheets>""" +
            sheets.mapIndexed { i, n -> """<sheet name="$n" sheetId="${i + 1}" r:id="rId${i + 1}"/>""" }.joinToString("") + "</sheets></workbook>",
        "xl/_rels/workbook.xml.rels" to """<?xml version="1.0"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">""" +
            sheets.indices.joinToString("") { i -> """<Relationship Id="rId${i + 1}" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet${i + 1}.xml"/>""" } +
            "</Relationships>",
        // cellXfs: 0 general, 1 built-in date (14), 2 custom "dd/mm/yyyy" (164), 3 "#,##0.00"
        "xl/styles.xml" to """<?xml version="1.0"?><styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
            <numFmts count="2"><numFmt numFmtId="164" formatCode="dd/mm/yyyy"/><numFmt numFmtId="165" formatCode="&quot;₹&quot;#,##0.00;[Red]-#,##0.00"/></numFmts>
            <cellStyleXfs count="1"><xf numFmtId="14"/></cellStyleXfs>
            <cellXfs count="5"><xf numFmtId="0"/><xf numFmtId="14"/><xf numFmtId="164"/><xf numFmtId="4"/><xf numFmtId="165"/></cellXfs></styleSheet>""",
    )

    /** A Paytm-style passbook: a summary sheet first, then the transactions with shared strings and signed amounts. */
    private fun paytmLike(): ByteArray {
        val shared = listOf("Date", "Transaction Details", "Amount", "UPI Ref No.", "Paid to Swiggy", "Received from Rahul", "Summary", "Total", "Time")
        val sst = """<?xml version="1.0"?><sst xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" count="${shared.size}">""" +
            shared.joinToString("") { if (it == "Paid to Swiggy") "<si><r><t>Paid to </t></r><r><t>Swiggy</t></r><rPh><t>x</t></rPh></si>" else "<si><t>$it</t></si>" } + "</sst>"
        val summary = """<?xml version="1.0"?><worksheet $NS><sheetData>
            <row r="1"><c r="A1" t="s"><v>6</v></c></row>
            <row r="2"><c r="A2" t="s"><v>7</v></c><c r="B2"><v>751.5</v></c></row>
            </sheetData></worksheet>"""
        // 46380 = 24 Dec 2026, 46379 = 23 Dec 2026. Column C is skipped on purpose in row 3 (sparse row).
        val txns = """<?xml version="1.0"?><worksheet $NS><sheetData>
            <row r="1"><c r="A1" t="s"><v>0</v></c><c r="B1" t="s"><v>8</v></c><c r="C1" t="s"><v>1</v></c><c r="D1" t="s"><v>2</v></c><c r="E1" t="s"><v>3</v></c></row>
            <row r="2"><c r="A2" s="2"><v>46380</v></c><c r="B2" t="inlineStr"><is><t>10:15 AM</t></is></c><c r="C2" t="s"><v>4</v></c><c r="D2" t="str"><v>-499</v></c><c r="E2" t="inlineStr"><is><t>436512345678</t></is></c></row>
            <row r="3"><c r="A3" s="1"><v>46379.8125</v></c><c r="C3" t="s"><v>5</v></c><c r="D3" t="inlineStr"><is><t>+1,000</t></is></c><c r="E3"><v>436512340000</v></c></row>
            <row r="4"><c r="A4" t="s"><v>7</v></c><c r="D4" s="3"><v>501</v></c></row>
            </sheetData></worksheet>"""
        return zip(workbook("Summary", "Passbook Payment History") + mapOf(
            "xl/sharedStrings.xml" to sst, "xl/worksheets/sheet1.xml" to summary, "xl/worksheets/sheet2.xml" to txns))
    }

    @Test fun readsSheetsInWorkbookOrderWithSharedStringsAndDates() {
        val bytes = paytmLike()
        assertTrue(Xlsx.looksLikeXlsx(bytes.copyOf(4)))
        val sheets = Xlsx.read(bytes)
        assertEquals(listOf("Summary", "Passbook Payment History"), sheets.map { it.name })
        assertEquals(listOf("Total", "751.5"), sheets[0].rows[1])
        val rows = sheets[1].rows
        assertEquals(listOf("Date", "Time", "Transaction Details", "Amount", "UPI Ref No."), rows[0])
        assertEquals("2026-12-24", rows[1][0])
        // Rich text runs are joined; phonetic runs dropped.
        assertEquals("Paid to Swiggy", rows[1][2])
        assertEquals("2026-12-23 19:30", rows[2][0])
        assertEquals("", rows[2][1]) // sparse row keeps column positions
        assertEquals("436512340000", rows[2][4])
    }

    @Test fun paytmSheetImportsThroughStatementImporter() {
        val sheets = Xlsx.read(paytmLike())
        val reports = sheets.map { StatementImporter.importRows("paytm.xlsx", it.rows, null, zone) }
        assertFalse(reports[0].headerFound)
        val rep = reports[1]
        assertTrue(rep.headerFound)
        assertEquals(2, rep.records.size)
        assertEquals(1, rep.skippedRows) // the "Total" row has no date
        val paid = rep.records[0]
        assertEquals(49900L, paid.amountPaise); assertEquals(Direction.DEBIT, paid.direction)
        assertEquals("Swiggy", paid.counterparty); assertEquals("436512345678", paid.ref)
        assertEquals(ts(2026, 12, 24), paid.timestamp)
        val got = rep.records[1]
        assertEquals(100000L, got.amountPaise); assertEquals(Direction.CREDIT, got.direction)
        assertEquals(ts(2026, 12, 23), got.timestamp)
        assertTrue(rep.records.all { it.source == Source.STATEMENT })
    }

    @Test fun bankWorkbookWithoutRelsFallsBackToSheetFiles() {
        val sheet = """<?xml version="1.0"?><worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData>
            <row><c t="inlineStr"><is><t>Statement of account</t></is></c></row>
            <row><c t="inlineStr"><is><t>Txn Date</t></is></c><c t="inlineStr"><is><t>Description</t></is></c><c t="inlineStr"><is><t>Debit</t></is></c><c t="inlineStr"><is><t>Credit</t></is></c><c t="inlineStr"><is><t>Balance</t></is></c></row>
            <row><c><v>46380</v></c><c t="inlineStr"><is><t>UPI-ZEPTO-436512345000</t></is></c><c><v>99.899999999999991</v></c><c/><c><v>1000.1000000000001</v></c></row>
            <row><c t="inlineStr"><is><t>25/12/2026</t></is></c><c t="inlineStr"><is><t>NEFT CR-ACME SALARY</t></is></c><c/><c><v>85000</v></c><c><v>86000.1</v></c></row>
            </sheetData></worksheet>"""
        val sheets = Xlsx.read(zip(mapOf("xl/worksheets/sheet1.xml" to sheet)))
        assertEquals(1, sheets.size)
        val rows = sheets[0].rows
        assertEquals("99.9", rows[2][2]); assertEquals("1000.1", rows[2][4])
        val rep = StatementImporter.importRows("bank.xlsx", rows, "1234", zone)
        assertEquals(2, rep.records.size)
        // A date column holding a bare serial (no date style) is still read as a date.
        assertEquals(ts(2026, 12, 24), rep.records[0].timestamp)
        assertEquals(9990L, rep.records[0].amountPaise); assertEquals(Direction.DEBIT, rep.records[0].direction)
        assertEquals(100010L, rep.records[0].balancePaise)
        assertEquals(Direction.CREDIT, rep.records[1].direction); assertEquals(8500000L, rep.records[1].amountPaise)
    }

    @Test fun numberAndDateFormatting() {
        assertEquals("1250.5", Xlsx.number("1250.5", false))
        assertEquals("1000", Xlsx.number("1E3", false))
        assertEquals("0.3", Xlsx.number("0.30000000000000004", false))
        assertEquals("2026-12-24", Xlsx.serialToText(BigDecimal("46380")))
        assertEquals("2026-12-23 19:30", Xlsx.serialToText(BigDecimal("46379.8125")))
        assertNull(Xlsx.serialToText(BigDecimal("-1")))
        assertTrue(Xlsx.isDateFormat("dd/mm/yyyy")); assertTrue(Xlsx.isDateFormat("d-mmm-yy h:mm"))
        assertFalse(Xlsx.isDateFormat("#,##0.00")); assertFalse(Xlsx.isDateFormat("0.00\" Dr\"")); assertFalse(Xlsx.isDateFormat("[Red]-#,##0.00"))
        assertEquals(27, Xlsx.columnIndex("AB12")); assertEquals(0, Xlsx.columnIndex("A1"))
    }

    @Test fun excelSerialOnlyInPlausibleRange() {
        assertNotNull(StatementImporter.excelSerialDate("46380"))
        assertNull(StatementImporter.excelSerialDate("499"))
        assertNull(StatementImporter.excelSerialDate("436512345678"))
    }

    @Test fun oldXlsAndNonZipAreRecognised() {
        assertTrue(Xlsx.looksLikeOldXls(byteArrayOf(0xD0.toByte(), 0xCF.toByte(), 0x11, 0xE0.toByte())))
        assertFalse(Xlsx.looksLikeXlsx("Date,Amount".toByteArray()))
        assertThrows(Xlsx.NotXlsxException::class.java) { Xlsx.read(zip(mapOf("word/document.xml" to "<w/>"))) }
    }

    @Test fun doctypeIsNotResolved() {
        val evil = """<?xml version="1.0"?><!DOCTYPE x [<!ENTITY e SYSTEM "file:///etc/passwd">]><worksheet><sheetData><row><c t="inlineStr"><is><t>&e;</t></is></c></row></sheetData></worksheet>"""
        // Either refused outright or parsed with the entity left empty; never the file's contents.
        val rows = try { Xlsx.read(zip(mapOf("xl/worksheets/sheet1.xml" to evil)))[0].rows } catch (_: Exception) { emptyList() }
        assertTrue(rows.flatten().none { it.contains("root") })
    }
}
