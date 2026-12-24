package com.shubhamy.paisalens.core

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.temporal.ChronoField
import java.util.Locale

/**
 * Imports bank / UPI-app statements exported as CSV (or XLS saved as CSV).
 * Header row and columns are detected by name, so most Indian bank and
 * PhonePe / GPay / Paytm exports work without configuration.
 */
object StatementImporter {

    data class Report(val records: List<ParsedRecord>, val skippedRows: Int, val headerFound: Boolean)

    /** Statement rows have no reliable time of day; we place them at noon local time. */
    const val STATEMENT_HOUR = 12

    private val DATE_COLS = listOf("transaction date", "txn date", "tran date", "date", "value date", "posting date")
    private val DESC_COLS = listOf("narration", "description", "particulars", "transaction details", "details", "remarks", "transaction remarks")
    private val DEBIT_COLS = listOf("withdrawal amt", "withdrawal amount", "withdrawal", "debit amount", "debit", "dr amount", "dr")
    private val CREDIT_COLS = listOf("deposit amt", "deposit amount", "deposit", "credit amount", "credit", "cr amount", "cr")
    private val AMOUNT_COLS = listOf("amount", "transaction amount", "amount (inr)", "amount(inr)")
    private val TYPE_COLS = listOf("type", "dr/cr", "cr/dr", "transaction type", "debit/credit")
    private val REF_COLS = listOf("upi ref no", "utr", "utr no", "reference no", "ref no", "chq/ref no", "chq./ref.no.", "reference", "transaction id", "ref")
    private val BAL_COLS = listOf("closing balance", "balance", "running balance", "available balance")

    fun import(fileName: String, content: String, accountLast4: String? = null, zone: ZoneId = ZoneId.systemDefault()): Report {
        val rows = parseCsv(content)
        val headerIdx = rows.indexOfFirst { row ->
            val cells = row.map(::norm)
            cells.any { c -> DATE_COLS.any { c == norm(it) } } &&
                cells.any { c -> (DEBIT_COLS + CREDIT_COLS + AMOUNT_COLS).any { c == norm(it) } }
        }
        if (headerIdx < 0) return Report(emptyList(), rows.size, headerFound = false)
        val header = rows[headerIdx].map(::norm)
        fun col(names: List<String>): Int = names.firstNotNullOfOrNull { n -> header.indexOf(norm(n)).takeIf { it >= 0 } } ?: -1

        val cDate = col(DATE_COLS); val cDesc = col(DESC_COLS); val cDebit = col(DEBIT_COLS)
        val cCredit = col(CREDIT_COLS); val cAmount = col(AMOUNT_COLS); val cType = col(TYPE_COLS)
        val cRef = col(REF_COLS); val cBal = col(BAL_COLS)

        val out = mutableListOf<ParsedRecord>()
        var skipped = 0
        for (row in rows.drop(headerIdx + 1)) {
            fun cell(i: Int) = if (i in row.indices) row[i].trim() else ""
            val date = parseDate(cell(cDate))
            if (date == null) { skipped++; continue }
            val desc = cell(cDesc)
            val debit = money(cell(cDebit)); val credit = money(cell(cCredit))
            val (amount, direction) = when {
                debit != null && debit > 0 -> debit to Direction.DEBIT
                credit != null && credit > 0 -> credit to Direction.CREDIT
                cAmount >= 0 -> {
                    val raw = cell(cAmount)
                    val a = money(raw)
                    val t = cell(cType).lowercase()
                    when {
                        a == null || a == 0L -> { skipped++; continue }
                        t.startsWith("d") || raw.trim().startsWith("-") || raw.lowercase().endsWith("dr") -> kotlin.math.abs(a) to Direction.DEBIT
                        t.startsWith("c") || raw.lowercase().endsWith("cr") -> kotlin.math.abs(a) to Direction.CREDIT
                        else -> { skipped++; continue }
                    }
                }
                else -> { skipped++; continue }
            }
            val ts = date.atZone(zone).toInstant().toEpochMilli()
            val lower = desc.lowercase()
            val kind = when {
                Regex("""\brev(?:ersal|ersed)?\b""").containsMatchIn(lower) -> Kind.REVERSAL
                lower.contains("refund") -> Kind.REFUND
                lower.contains("cashback") && direction == Direction.CREDIT -> Kind.CASHBACK
                Regex("""\batm\b|cash wdl|nwd|cash withdrawal""").containsMatchIn(lower) -> Kind.CASH_WITHDRAWAL
                Regex("""\bcred\b|cc ?payment|credit card|card ?bill""").containsMatchIn(lower) && direction == Direction.DEBIT -> Kind.BILL_PAYMENT
                else -> Kind.PAYMENT
            }
            val refCell = cell(cRef).takeIf { it.length >= 9 && it.any(Char::isDigit) && !it.all { ch -> ch == '0' } }
            val rowText = row.joinToString(",")
            out += ParsedRecord(
                source = Source.STATEMENT,
                sender = fileName,
                timestamp = ts,
                amountPaise = amount,
                direction = direction,
                kind = kind,
                channel = when {
                    lower.contains("upi") -> Channel.UPI
                    Regex("""\b(pos|card|ecom)\b""").containsMatchIn(lower) -> Channel.CARD
                    kind == Kind.CASH_WITHDRAWAL -> Channel.ATM
                    Regex("""\b(neft|imps|rtgs)\b""").containsMatchIn(lower) -> Channel.NETBANKING
                    else -> Channel.OTHER
                },
                ref = (refCell ?: Regex("""\b(\d{12})\b""").find(desc)?.groupValues?.get(1))?.uppercase(),
                accountLast4 = accountLast4,
                counterparty = narrationCounterparty(desc),
                balancePaise = money(cell(cBal))?.let { kotlin.math.abs(it) },
                // Statement rows are identified by content, not file name, so re-importing
                // the same or an overlapping statement never adds rows twice.
                rawHash = rawHashOf(Source.STATEMENT, accountLast4 ?: "", ts, rowText.lowercase()),
                raw = rowText,
            )
        }
        return Report(out, skipped, headerFound = true)
    }

    /** "UPI-SWIGGY-swiggy@icici-ICIC0001-436512345678-Payment" -> "SWIGGY". */
    fun narrationCounterparty(desc: String): String? {
        val d = desc.trim()
        if (d.isEmpty()) return null
        Regex("""^UPI[-/](?:P2[AM][-/])?(?:DR[-/]|CR[-/])?(?:\d{9,}[-/])?([^-/]+)""", RegexOption.IGNORE_CASE).find(d)?.let {
            val v = it.groupValues[1].trim()
            if (v.isNotEmpty() && !v.all(Char::isDigit)) return v.take(40)
        }
        Regex("""^(?:POS|ECOM|NEFT|IMPS|RTGS)[\s\-/:]+(?:[A-Z0-9]*\d[A-Z0-9]*[\s\-/:]+)?([A-Za-z][A-Za-z0-9 &.]+)""", RegexOption.IGNORE_CASE).find(d)?.let {
            return it.groupValues[1].trim().take(40)
        }
        Regex("""(?:paid to|sent to|received from|to|from)\s+(.+)$""", RegexOption.IGNORE_CASE).find(d)?.let {
            return it.groupValues[1].trim().take(40)
        }
        return d.take(40)
    }

    /** "Withdrawal Amt." -> "withdrawal amt", "Chq./Ref.No." -> "chq/refno". Column names go through the same function. */
    private fun norm(s: String) = s.trim().trim('"').lowercase().replace(".", "").replace(Regex("""\s+"""), " ").trim()

    fun money(s: String): Long? {
        val t = s.trim().replace("₹", "").replace(Regex("""(?i)\b(rs\.?|inr|dr|cr)\b"""), "").replace(",", "").trim()
        if (t.isEmpty() || t == "-") return null
        val neg = t.startsWith("-") || (t.startsWith("(") && t.endsWith(")"))
        val n = t.trim('-', '(', ')', ' ')
        val p = Amounts.toPaise(n) ?: return null
        return if (neg) -p else p
    }

    private val DATE_FORMATS: List<DateTimeFormatter> = listOf(
        "dd/MM/yyyy", "dd/MM/yy", "dd-MM-yyyy", "dd-MM-yy", "yyyy-MM-dd", "dd.MM.yyyy",
        "dd MMM yyyy", "dd-MMM-yyyy", "dd-MMM-yy", "dd MMM yy", "MMM dd, yyyy", "MMM d, yyyy", "d MMM yyyy", "dd/MMM/yyyy",
    ).map {
        DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern(it)
            .parseDefaulting(ChronoField.HOUR_OF_DAY, STATEMENT_HOUR.toLong())
            .toFormatter(Locale.ENGLISH)
    }

    fun parseDate(s: String): LocalDateTime? {
        val t = s.trim().trim('"')
        if (t.isEmpty()) return null
        // Drop a trailing time ("24/12/2026 10:15 AM", "Dec 24, 2026 10:15 pm").
        val datePart = t.replace(Regex("""[ T]+\d{1,2}:\d{2}(?::\d{2})?\s*(?:[AaPp][Mm])?$"""), "").trim()
        for (f in DATE_FORMATS) {
            try { return LocalDate.parse(datePart, f).atTime(STATEMENT_HOUR, 0) } catch (_: Exception) {}
        }
        return null
    }

    /** RFC-4180-ish CSV: quotes, escaped quotes, CRLF, and tab- or semicolon-separated files. */
    fun parseCsv(content: String): List<List<String>> {
        val text = content.removePrefix("\uFEFF")
        if (text.isBlank()) return emptyList()
        // Banks put a few title lines above the header, so look at the first 20 lines.
        val sep = listOf(',', '\t', ';').maxBy { s -> text.lineSequence().take(20).sumOf { l -> l.count { it == s } } }
        val rows = mutableListOf<List<String>>()
        var row = mutableListOf<String>()
        val cell = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            if (inQuotes) {
                if (ch == '"') {
                    if (i + 1 < text.length && text[i + 1] == '"') { cell.append('"'); i++ } else inQuotes = false
                } else cell.append(ch)
            } else when (ch) {
                '"' -> inQuotes = true
                sep -> { row.add(cell.toString()); cell.clear() }
                '\r' -> {}
                '\n' -> { row.add(cell.toString()); cell.clear(); if (row.any { it.isNotBlank() }) rows.add(row); row = mutableListOf() }
                else -> cell.append(ch)
            }
            i++
        }
        row.add(cell.toString())
        if (row.any { it.isNotBlank() }) rows.add(row)
        return rows
    }
}
