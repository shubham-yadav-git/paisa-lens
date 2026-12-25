package com.shubhamy.paisalens.core

import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.StringReader
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.util.Locale
import java.util.zip.ZipInputStream
import javax.xml.parsers.SAXParserFactory

/**
 * Reads the cell values of an Excel .xlsx file (PhonePe, Paytm and bank exports) without a
 * spreadsheet library: an .xlsx is a zip of XML parts, read here with java.util.zip and SAX
 * (both on Android and on the JVM). Date-formatted cells come out as "yyyy-MM-dd" text and
 * numbers as plain decimals, so StatementImporter's column detection works on the rows as is.
 */
object Xlsx {

    class Sheet(val name: String, val rows: List<List<String>>)

    class NotXlsxException(msg: String) : Exception(msg)

    /** Zip local-file header "PK\u0003\u0004". */
    fun looksLikeXlsx(head: ByteArray): Boolean =
        head.size >= 4 && head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte() && head[2] == 3.toByte() && head[3] == 4.toByte()

    /** OLE2 compound file: the old binary .xls format, which this reader does not handle. */
    fun looksLikeOldXls(head: ByteArray): Boolean =
        head.size >= 4 && head[0] == 0xD0.toByte() && head[1] == 0xCF.toByte() && head[2] == 0x11.toByte() && head[3] == 0xE0.toByte()

    private const val MAX_PART_BYTES = 64L * 1024 * 1024

    fun read(bytes: ByteArray): List<Sheet> = read(ByteArrayInputStream(bytes))

    /** All worksheets in workbook order. */
    fun read(input: InputStream): List<Sheet> {
        val parts = mutableMapOf<String, ByteArray>()
        var total = 0L
        ZipInputStream(input).use { zip ->
            while (true) {
                val e = zip.nextEntry ?: break
                val name = e.name.trimStart('/')
                val wanted = name == "xl/workbook.xml" || name == "xl/_rels/workbook.xml.rels" || name == "xl/sharedStrings.xml" ||
                    name == "xl/styles.xml" || (name.startsWith("xl/worksheets/") && name.endsWith(".xml"))
                if (!wanted || e.isDirectory) continue
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = zip.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > MAX_PART_BYTES) throw NotXlsxException("spreadsheet too large")
                    out.write(buf, 0, n)
                }
                parts[name] = out.toByteArray()
            }
        }
        if (parts.keys.none { it.startsWith("xl/worksheets/") }) throw NotXlsxException("no worksheets")

        val shared = parts["xl/sharedStrings.xml"]?.let(::sharedStrings) ?: emptyList()
        val dateStyles = parts["xl/styles.xml"]?.let(::dateStyles) ?: emptySet()

        // Sheet order and names come from workbook.xml; targets from its relationships.
        val rels = parts["xl/_rels/workbook.xml.rels"]?.let(::relationships) ?: emptyMap()
        val ordered = mutableListOf<Pair<String, String>>()
        parts["xl/workbook.xml"]?.let { wb ->
            for ((name, rid) in workbookSheets(wb)) {
                val target = rels[rid] ?: continue
                val path = if (target.startsWith("/")) target.trimStart('/') else "xl/" + target.removePrefix("./")
                if (path in parts) ordered += name to path
            }
        }
        if (ordered.isEmpty()) {
            parts.keys.filter { it.startsWith("xl/worksheets/") }
                .sortedBy { Regex("""(\d+)""").find(it)?.value?.toIntOrNull() ?: Int.MAX_VALUE }
                .forEach { ordered += it.substringAfterLast('/').removeSuffix(".xml") to it }
        }
        return ordered.map { (name, path) -> Sheet(name, sheetRows(parts.getValue(path), shared, dateStyles)) }
    }

    // ---- XML parts ----

    private fun parse(bytes: ByteArray, handler: DefaultHandler) {
        val f = SAXParserFactory.newInstance()
        f.isNamespaceAware = false
        f.isValidating = false
        for (feature in listOf("http://apache.org/xml/features/disallow-doctype-decl" to true,
            "http://xml.org/sax/features/external-general-entities" to false,
            "http://xml.org/sax/features/external-parameter-entities" to false)) {
            try { f.setFeature(feature.first, feature.second) } catch (_: Exception) {}
        }
        val reader = f.newSAXParser().xmlReader
        reader.contentHandler = handler
        reader.errorHandler = handler
        // Never resolve anything outside the file.
        reader.entityResolver = org.xml.sax.EntityResolver { _, _ -> InputSource(StringReader("")) }
        reader.parse(InputSource(ByteArrayInputStream(bytes)))
    }

    private fun local(qName: String) = qName.substringAfter(':')

    private fun attr(a: Attributes, name: String): String? {
        for (i in 0 until a.length) if (local(a.getQName(i)) == name) return a.getValue(i)
        return null
    }

    private val ESCAPED = Regex("""_x([0-9A-Fa-f]{4})_""")
    private fun unescape(s: String) = if (!s.contains("_x")) s else ESCAPED.replace(s) { it.groupValues[1].toInt(16).toChar().toString() }

    internal fun sharedStrings(bytes: ByteArray): List<String> {
        val out = mutableListOf<String>()
        parse(bytes, object : DefaultHandler() {
            val sb = StringBuilder(); var inSi = false; var inT = false; var phonetic = 0
            override fun startElement(uri: String?, ln: String?, qName: String, a: Attributes) {
                when (local(qName)) {
                    "si" -> { inSi = true; sb.clear() }
                    "rPh" -> phonetic++
                    "t" -> inT = inSi && phonetic == 0
                }
            }
            override fun endElement(uri: String?, ln: String?, qName: String) {
                when (local(qName)) {
                    "si" -> { out += unescape(sb.toString()); inSi = false }
                    "rPh" -> phonetic--
                    "t" -> inT = false
                }
            }
            override fun characters(ch: CharArray, start: Int, length: Int) { if (inT) sb.append(ch, start, length) }
        })
        return out
    }

    private val BUILTIN_DATE_FORMATS = (14..22).toSet() + (27..36) + (45..47) + (50..58)

    /** Indexes into cellXfs whose number format shows a date. */
    internal fun dateStyles(bytes: ByteArray): Set<Int> {
        val custom = mutableMapOf<Int, String>()
        val xfFormats = mutableListOf<Int>()
        parse(bytes, object : DefaultHandler() {
            var inCellXfs = false
            override fun startElement(uri: String?, ln: String?, qName: String, a: Attributes) {
                when (local(qName)) {
                    "numFmt" -> attr(a, "numFmtId")?.toIntOrNull()?.let { custom[it] = attr(a, "formatCode").orEmpty() }
                    "cellXfs" -> inCellXfs = true
                    "xf" -> if (inCellXfs) xfFormats += attr(a, "numFmtId")?.toIntOrNull() ?: 0
                }
            }
            override fun endElement(uri: String?, ln: String?, qName: String) { if (local(qName) == "cellXfs") inCellXfs = false }
        })
        return xfFormats.indices.filter { i ->
            val id = xfFormats[i]
            id in BUILTIN_DATE_FORMATS || custom[id]?.let(::isDateFormat) == true
        }.toSet()
    }

    /** "dd/mm/yyyy" and "d-mmm-yy h:mm" are dates; "#,##0.00", "0.00\" Dr\"" and "[Red]-0.00" are not. */
    internal fun isDateFormat(code: String): Boolean {
        val bare = code.replace(Regex(""""[^"]*""""), "").replace(Regex("""\[[^\]]*]"""), "").replace(Regex("""\\."""), "").lowercase()
        return bare.any { it == 'd' || it == 'm' || it == 'y' }
    }

    private fun relationships(bytes: ByteArray): Map<String, String> {
        val out = mutableMapOf<String, String>()
        parse(bytes, object : DefaultHandler() {
            override fun startElement(uri: String?, ln: String?, qName: String, a: Attributes) {
                if (local(qName) == "Relationship") {
                    val id = attr(a, "Id"); val target = attr(a, "Target")
                    if (id != null && target != null) out[id] = target
                }
            }
        })
        return out
    }

    private fun workbookSheets(bytes: ByteArray): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        parse(bytes, object : DefaultHandler() {
            override fun startElement(uri: String?, ln: String?, qName: String, a: Attributes) {
                if (local(qName) == "sheet") {
                    val rid = attr(a, "id") ?: return
                    out += (attr(a, "name") ?: rid) to rid
                }
            }
        })
        return out
    }

    /** "B12" -> 1; "AA3" -> 26. */
    internal fun columnIndex(ref: String): Int {
        var n = 0
        for (ch in ref) { if (ch in 'A'..'Z') n = n * 26 + (ch - 'A' + 1) else if (ch in 'a'..'z') n = n * 26 + (ch - 'a' + 1) else break }
        return n - 1
    }

    internal fun sheetRows(bytes: ByteArray, shared: List<String>, dateStyles: Set<Int>): List<List<String>> {
        val rows = mutableListOf<List<String>>()
        parse(bytes, object : DefaultHandler() {
            var row: MutableMap<Int, String>? = null
            var col = -1; var nextCol = 0
            var type: String? = null; var style = 0
            val value = StringBuilder(); var inValue = false; var inInlineT = false; var inIs = false

            override fun startElement(uri: String?, ln: String?, qName: String, a: Attributes) {
                when (local(qName)) {
                    "row" -> { row = sortedMapOf(); nextCol = 0 }
                    "c" -> {
                        col = attr(a, "r")?.let(::columnIndex)?.takeIf { it >= 0 } ?: nextCol
                        type = attr(a, "t"); style = attr(a, "s")?.toIntOrNull() ?: 0
                        value.clear()
                    }
                    "v" -> inValue = true
                    "is" -> inIs = true
                    "t" -> inInlineT = inIs
                }
            }

            override fun endElement(uri: String?, ln: String?, qName: String) {
                when (local(qName)) {
                    "v" -> inValue = false
                    "t" -> inInlineT = false
                    "is" -> inIs = false
                    "c" -> {
                        val raw = value.toString()
                        val text = when (type) {
                            "s" -> raw.trim().toIntOrNull()?.let { shared.getOrNull(it) }.orEmpty()
                            "inlineStr", "str" -> unescape(raw)
                            "b" -> if (raw.trim() == "1") "TRUE" else "FALSE"
                            "e" -> ""
                            "d" -> raw.trim()
                            else -> number(raw.trim(), style in dateStyles)
                        }
                        if (text.isNotEmpty()) row?.put(col, text)
                        nextCol = col + 1
                    }
                    "row" -> {
                        val r = row ?: return
                        if (r.values.any { it.isNotBlank() }) {
                            val width = (r.keys.maxOrNull() ?: -1) + 1
                            rows += List(width) { r[it] ?: "" }
                        }
                        row = null
                    }
                }
            }

            override fun characters(ch: CharArray, start: Int, length: Int) {
                if (inValue || inInlineT) value.append(ch, start, length)
            }
        })
        return rows
    }

    /** A numeric cell as text: a date when its style is a date format, else a plain decimal ("1250.5", never "1.2505E3"). */
    internal fun number(raw: String, isDate: Boolean): String {
        if (raw.isEmpty()) return ""
        val v = raw.toBigDecimalOrNull() ?: return raw
        if (isDate) serialToText(v)?.let { return it }
        val scaled = if (v.scale() > 2) v.setScale(2, RoundingMode.HALF_UP) else v
        return scaled.stripTrailingZeros().let { if (it.scale() < 0) it.setScale(0) else it }.toPlainString()
    }

    /** Excel day serial (days since 1899-12-30, fraction = time of day) as "yyyy-MM-dd" or "yyyy-MM-dd HH:mm". */
    internal fun serialToText(v: BigDecimal): String? {
        if (v < BigDecimal(1) || v >= BigDecimal(2958466)) return null
        val days = v.toLong()
        val date = LocalDate.of(1899, 12, 30).plusDays(days)
        val minutes = v.subtract(BigDecimal(days)).multiply(BigDecimal(1440)).setScale(0, RoundingMode.HALF_UP).toInt()
        return if (minutes in 1 until 1440) "%s %02d:%02d".format(Locale.ROOT, date, minutes / 60, minutes % 60) else date.toString()
    }
}
