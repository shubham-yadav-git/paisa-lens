package com.shubhamy.paisalens.core

/** What to tell the user when a PDF didn't read cleanly (same words as iOS). */
object ImportNotice {
    const val NOT_ENGLISH = "This statement isn't in English. Switch the app's language to English, download the statement again and import that."
    const val NOTHING = "No transactions found in this PDF. If your bank or app offers a CSV or Excel download, import that instead."
    const val UNREADABLE_PDF = "Couldn't read that PDF. If it's a scanned image, ask your bank for a CSV or Excel statement."

    /** The copy action is offered for these: nothing read, rows that couldn't be read, or totals that don't add up. */
    fun needsReport(r: StatementImporter.Report): Boolean =
        r.records.isEmpty() || r.sumMismatch || r.reader == GooglePayReader.READER && r.skippedRows > 0

    /** Null when there is nothing to add to the usual import summary. */
    fun message(r: StatementImporter.Report): String? {
        val left = r.skippedStatus
        val leftOut = if (left == 0) null else "$left failed or pending ${if (left == 1) "payment was" else "payments were"} not imported."
        if (r.records.isEmpty()) {
            if (r.notEnglish) return NOT_ENGLISH
            if (leftOut != null && r.skippedRows == 0) return "No completed payments to import. $leftOut"
            return NOTHING
        }
        val parts = mutableListOf<String>()
        if (r.skippedRows > 0 && (r.sumMismatch || r.reader == GooglePayReader.READER)) {
            parts += "Read ${r.records.size} of about ${r.records.size + r.skippedRows} payments; ${r.skippedRows} couldn't be read — see skipped lines."
        } else if (r.sumMismatch) {
            val read = mutableListOf<String>()
            val says = mutableListOf<String>()
            r.expectedSentPaise?.let { if (it != r.readSentPaise) { read += "${Amounts.format(r.readSentPaise)} sent"; says += "${Amounts.format(it)} sent" } }
            r.expectedReceivedPaise?.let { if (it != r.readReceivedPaise) { read += "${Amounts.format(r.readReceivedPaise)} received"; says += "${Amounts.format(it)} received" } }
            parts += "The payments read add up to ${read.joinToString(" and ")}, but the statement says ${says.joinToString(" and ")}."
        }
        leftOut?.let { parts += it }
        return parts.joinToString(" ").ifEmpty { null }
    }
}

/**
 * The layout of a statement with everything private removed, for the user to paste to the developer:
 * letters become a / A (except a short list of words statements are built from), digits become 9.
 * Nothing is sent anywhere. Same output as LayoutReport.swift for the same input.
 */
object LayoutReport {
    const val MAX_LINES = 80
    private const val MAX_LINE_CHARS = 160

    private val WORDS = setOf(
        "paid", "to", "from", "received", "sent", "self", "transfer", "upi", "transaction", "txn", "ref", "id", "utr", "by",
        "debited", "credited", "google", "pay", "statement", "page", "of", "date", "time", "amount", "details", "failed",
        "pending", "refund", "cashback", "am", "pm", "rs", "inr", "bank",
        "jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "sept", "oct", "nov", "dec",
        "january", "february", "march", "april", "june", "july", "august", "september", "october", "november", "december",
    )

    /** Labels as they look when extraction loses the spaces; longest first. */
    private val JOINED = listOf(
        "moneyreceivedfrom", "upitransactionid", "selftransferfrom", "transactionstatement", "selftransferto", "upitransaction",
        "transactionid", "receivedfrom", "moneysentto", "cashbackfrom", "debitedfrom", "refundfrom", "creditedto", "upirefno",
        "paidvia", "paidto", "paidby", "sentto",
    )

    private const val KEPT_SYMBOLS = "₹₨\uFFFD−–—•·"

    private fun isLetter(cp: Int) = when (Character.getType(cp).toByte()) {
        Character.UPPERCASE_LETTER, Character.LOWERCASE_LETTER, Character.TITLECASE_LETTER, Character.MODIFIER_LETTER,
        Character.OTHER_LETTER, Character.NON_SPACING_MARK, Character.COMBINING_SPACING_MARK, Character.ENCLOSING_MARK -> true
        else -> false
    }

    private fun isNumber(cp: Int) = when (Character.getType(cp).toByte()) {
        Character.DECIMAL_DIGIT_NUMBER, Character.LETTER_NUMBER, Character.OTHER_NUMBER -> true
        else -> false
    }

    private fun codePoints(s: String): IntArray {
        val out = IntArray(s.codePointCount(0, s.length))
        var i = 0
        var n = 0
        while (i < s.length) { val cp = s.codePointAt(i); out[n++] = cp; i += Character.charCount(cp) }
        return out
    }

    fun mask(line: String): String {
        val cps = codePoints(line)
        val out = StringBuilder()
        var i = 0
        while (i < cps.size) {
            val cp = cps[i]
            if (isLetter(cp)) {
                var j = i
                while (j < cps.size && isLetter(cps[j])) j++
                val run = StringBuilder()
                for (k in i until j) run.appendCodePoint(cps[k])
                val lower = run.toString().lowercase()
                // "Ò" alone is what a rupee sign turns into in some fonts.
                val keep = when {
                    lower in WORDS || run.toString() == "Ò" -> j - i
                    else -> JOINED.firstOrNull { lower.startsWith(it) }?.length ?: 0
                }
                for (k in i until j) {
                    val type = Character.getType(cps[k]).toByte()
                    if (k - i < keep) out.appendCodePoint(cps[k])
                    else out.append(if (type == Character.UPPERCASE_LETTER || type == Character.TITLECASE_LETTER) 'A' else 'a')
                }
                i = j
                continue
            }
            when {
                isNumber(cp) -> out.append('9')
                cp == 9 || cp in 0x20..0x7E -> out.appendCodePoint(cp)
                // Odd spaces and invisible characters are what break readers, so they stay visible.
                cp == 0xA0 || cp in 0x2000..0x200A || cp == 0x202F || cp == 0x205F || cp == 0x3000 -> out.append('~')
                cp == 0xAD || cp in 0x200B..0x200F || cp in 0x2060..0x2064 || cp == 0xFEFF -> out.append('^')
                cp <= 0xFFFF && KEPT_SYMBOLS.indexOf(cp.toChar()) >= 0 -> out.appendCodePoint(cp)
                else -> out.append('*')
            }
            i++
        }
        return out.toString()
    }

    fun build(text: String, pages: Int, reader: String, rows: Int, skipped: Map<String, Int>, totals: String, notEnglish: Boolean = false): String {
        val lines = text.replace("\r\n", "\n").replace("\r", "\n").split("\n").map { it.trim(' ', '\t') }.filter { it.isNotEmpty() }
        val reasons = skipped.filterValues { it > 0 }.toSortedMap().entries.joinToString(", ") { "${it.key}=${it.value}" }
        val head = listOfNotNull(
            "Paisa Lens layout report v1", "pages: $pages", "lines: ${lines.size}", "reader: ${reader.ifEmpty { "none" }}",
            "rows: $rows", "skipped: ${reasons.ifEmpty { "none" }}", "totals: $totals", if (notEnglish) "problem: not English" else null, "---",
        )
        val body = lines.take(MAX_LINES).map { line ->
            val m = mask(line)
            if (m.length > MAX_LINE_CHARS) m.substring(0, m.offsetByCodePoints(0, minOf(MAX_LINE_CHARS, m.codePointCount(0, m.length)))) else m
        }
        return (head + body).joinToString("\n")
    }

    /** The report when no statement came out of the file. [error] is an exception's class name, never its message. */
    fun failure(stage: String, pages: Int, error: String?): String =
        build("", pages, "none", 0, mapOf("failed at $stage${error?.let { " ($it)" }.orEmpty()}" to 1), "none")

    /** The report for a parsed statement. */
    fun of(text: String, pages: Int, r: StatementImporter.Report): String {
        val reasons = r.skipReasons.toMutableMap()
        val other = r.skippedRows - reasons.values.sum()
        if (other > 0) reasons["unread"] = other
        reasons["status"] = r.skippedStatus
        val totals = when { r.expectedSentPaise == null && r.expectedReceivedPaise == null -> "none"; r.sumMismatch -> "mismatch"; else -> "match" }
        return build(text, pages, r.reader, r.records.size, reasons, totals, r.notEnglish)
    }
}
