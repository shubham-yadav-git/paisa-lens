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

    /**
     * [openingPaise] / [closingPaise]: the balance before the first and after the last row, as printed
     * on the statement or worked out from the running balance; null when the statement has neither.
     * [skippedLines]: the raw text of rows that weren't read (capped, for "Add manually").
     * [upiApp]: a UPI-app statement (PhonePe), which lists only that app's payments, so it can't be
     * reconciled against a bank account.
     *
     * The rest is filled by the PDF readers. [skippedStatus] / [statusLines]: payments marked failed,
     * pending and the like, which moved no money. [expectedSentPaise] / [expectedReceivedPaise]: the
     * totals printed on a Google Pay statement; [readSentPaise] / [readReceivedPaise]: what the rows
     * read add up to on the same basis (no self transfers).
     */
    data class Report(
        val records: List<ParsedRecord>, val skippedRows: Int, val headerFound: Boolean,
        val openingPaise: Long? = null, val closingPaise: Long? = null,
        val skippedLines: List<String> = emptyList(), val upiApp: Boolean = false,
        val reader: String = "", val skippedStatus: Int = 0, val statusLines: List<String> = emptyList(),
        val skipReasons: Map<String, Int> = emptyMap(), val notEnglish: Boolean = false,
        val expectedSentPaise: Long? = null, val expectedReceivedPaise: Long? = null,
        val readSentPaise: Long = 0, val readReceivedPaise: Long = 0,
    ) {
        val sumMismatch: Boolean
            get() = expectedSentPaise != null && expectedSentPaise != readSentPaise ||
                expectedReceivedPaise != null && expectedReceivedPaise != readReceivedPaise
    }

    const val MAX_SKIPPED_LINES = 50
    const val MAX_SKIPPED_LINE_CHARS = 300

    /** Adds the skipped line (capped) to [into]. */
    internal fun keepSkipped(into: MutableList<String>, line: String) {
        val t = line.trim()
        if (t.isNotEmpty() && into.size < MAX_SKIPPED_LINES) into += t.take(MAX_SKIPPED_LINE_CHARS)
    }

    /**
     * The statement's opening and closing balance: [explicitOpening] / [explicitClosing] when printed,
     * else from the running balance of the first and last row. Rows may be listed oldest- or
     * newest-first; the order in which more running balances add up wins (then the dates).
     */
    fun withBalances(r: Report, explicitOpening: Long? = null, explicitClosing: Long? = null): Report {
        val rows = r.records
        fun signed(p: ParsedRecord) = if (p.direction == Direction.CREDIT) p.amountPaise else -p.amountPaise
        var fwd = 0; var bwd = 0
        for (i in 1 until rows.size) {
            val a = rows[i - 1]; val b = rows[i]
            if (a.balancePaise == null || b.balancePaise == null) continue
            if (b.balancePaise == a.balancePaise + signed(b)) fwd++
            if (a.balancePaise == b.balancePaise + signed(a)) bwd++
        }
        val newestFirst = if (fwd != bwd) bwd > fwd else rows.size > 1 && rows.first().timestamp > rows.last().timestamp
        val chron = if (newestFirst) rows.reversed() else rows
        val first = chron.firstOrNull(); val last = chron.lastOrNull()
        val opening = explicitOpening ?: first?.balancePaise?.let { it - signed(first) }
        val closing = explicitClosing ?: last?.balancePaise
        return r.copy(openingPaise = opening, closingPaise = closing)
    }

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

    /** Columns that say which of the user's accounts each row is on (PhonePe's "Account": "XXXXXXXX3531"). */
    private val ACCOUNT_COLS = listOf("account", "account no")
    /** Where a statement has one column per direction, the other one names the other party. */
    private val FROM_COLS = listOf("paid by", "debited from")
    private val TO_COLS = listOf("credited to")
    private val MASKED_CELL = Regex("""^[Xx*•]{2,}\d{3,6}$""")
    private val TRAILING_DIGITS = Regex("""\d{3,}$""")

    /** The named account columns for a row of [direction], else the first column whose cells are mostly masked account numbers. */
    private fun accountColumns(header: List<String>, rows: List<List<String>>): (Direction) -> List<Int> {
        fun at(names: List<String>) = names.map { header.indexOf(it) }.filter { it >= 0 }
        val both = at(ACCOUNT_COLS); val from = at(FROM_COLS); val to = at(TO_COLS)
        if ((both + from + to).isNotEmpty()) return { d -> both + if (d == Direction.DEBIT) from else to }
        val masked = listOfNotNull(header.indices.firstOrNull { i ->
            val cells = rows.mapNotNull { r -> r.getOrNull(i)?.trim()?.takeIf { it.isNotEmpty() } }
            cells.count(MASKED_CELL::matches) * 2 > cells.size
        })
        return { masked }
    }

    fun import(fileName: String, content: String, accountLast4: String? = null, zone: ZoneId = ZoneId.systemDefault()): Report =
        importRows(fileName, parseCsv(content), accountLast4, zone)

    /** Rows of cells from any tabular source (CSV, an Excel sheet); the header row is found by column names. */
    fun importRows(fileName: String, rows: List<List<String>>, accountLast4: String? = null, zone: ZoneId = ZoneId.systemDefault()): Report {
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
        val cAccounts = accountColumns(header, rows.drop(headerIdx + 1))

        val out = mutableListOf<ParsedRecord>()
        var skipped = 0
        val skippedLines = mutableListOf<String>()
        for (row in rows.drop(headerIdx + 1)) {
            fun cell(i: Int) = if (i in row.indices) row[i].trim() else ""
            fun skip() { skipped++; keepSkipped(skippedLines, row.joinToString(",")) }
            val date = parseDate(cell(cDate)) ?: excelSerialDate(cell(cDate))
            if (date == null) { skip(); continue }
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
                        a == null || a == 0L -> { skip(); continue }
                        t.startsWith("d") || raw.trim().startsWith("-") || raw.lowercase().endsWith("dr") -> kotlin.math.abs(a) to Direction.DEBIT
                        // Paytm writes received money as "+1,000".
                        t.startsWith("c") || raw.trim().startsWith("+") || raw.lowercase().endsWith("cr") -> kotlin.math.abs(a) to Direction.CREDIT
                        else -> { skip(); continue }
                    }
                }
                else -> { skip(); continue }
            }
            val ts = date.atZone(zone).toInstant().toEpochMilli()
            val refCell = cell(cRef).takeIf { it.length >= 9 && it.any(Char::isDigit) && !it.all { ch -> ch == '0' } }
            // The row's own account wins over the one picked for the whole statement.
            val account = cAccounts(direction).firstNotNullOfOrNull { TRAILING_DIGITS.find(cell(it))?.value?.takeLast(4) } ?: accountLast4
            out += record(fileName, desc, amount, direction, ts, refCell, account, money(cell(cBal))?.let { kotlin.math.abs(it) }, row.joinToString(","))
        }
        return withBalances(Report(out, skipped, headerFound = true, skippedLines = skippedLines))
    }

    private val REV = Regex("""\brev(?:ersal|ersed)?\b""")
    private val ATM = Regex("""\batm\b|cash wdl|nwd|cash withdrawal""")
    private val BILL = Regex("""\bcred\b|cc ?payment|credit card|card ?bill""")
    private val CARDISH = Regex("""\b(pos|card|ecom)\b""")
    private val NETB = Regex("""\b(neft|imps|rtgs)\b""")
    private val REF12 = Regex("""\b(\d{12})\b""")

    /** One statement row as a record; shared by the CSV, Excel and PDF importers. */
    fun record(
        fileName: String, desc: String, amount: Long, direction: Direction, ts: Long, ref: String?,
        accountLast4: String?, balance: Long?, rowText: String, channel: Channel? = null, counterparty: String? = null,
    ): ParsedRecord {
        val lower = desc.lowercase()
        val kind = when {
            REV.containsMatchIn(lower) -> Kind.REVERSAL
            lower.contains("refund") -> Kind.REFUND
            lower.contains("cashback") && direction == Direction.CREDIT -> Kind.CASHBACK
            ATM.containsMatchIn(lower) -> Kind.CASH_WITHDRAWAL
            BILL.containsMatchIn(lower) && direction == Direction.DEBIT -> Kind.BILL_PAYMENT
            else -> Kind.PAYMENT
        }
        return ParsedRecord(
            source = Source.STATEMENT,
            sender = fileName,
            timestamp = ts,
            amountPaise = amount,
            direction = direction,
            kind = kind,
            channel = channel ?: when {
                lower.contains("upi") -> Channel.UPI
                CARDISH.containsMatchIn(lower) -> Channel.CARD
                kind == Kind.CASH_WITHDRAWAL -> Channel.ATM
                NETB.containsMatchIn(lower) -> Channel.NETBANKING
                else -> Channel.OTHER
            },
            ref = (ref ?: REF12.find(desc)?.groupValues?.get(1))?.uppercase(),
            accountLast4 = accountLast4,
            counterparty = counterparty ?: narrationCounterparty(desc),
            balancePaise = balance,
            // Statement rows are identified by content, not file name, so re-importing
            // the same or an overlapping statement never adds rows twice.
            rawHash = rawHashOf(Source.STATEMENT, accountLast4 ?: "", ts, rowText.lowercase()),
            raw = rowText,
        )
    }

    /**
     * Excel stores dates as days since 1899-12-30 ("46015" is 24 Dec 2025). Only used for the
     * date column, and only for values between 1970 and 2099, so amounts are never read as dates.
     */
    fun excelSerialDate(s: String): LocalDateTime? {
        val v = s.trim().toDoubleOrNull() ?: return null
        if (v < 25569 || v >= 73051) return null
        return LocalDate.of(1899, 12, 30).plusDays(v.toLong()).atTime(STATEMENT_HOUR, 0)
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
        // Single-letter fields also read two digits, so "1/12/2026" and "01/12/2026" both work (as on iOS).
        "d/M/yyyy", "d/M/yy", "d-M-yyyy", "d-M-yy", "yyyy-M-d", "d.M.yyyy",
        "d MMM yyyy", "d-MMM-yyyy", "d-MMM-yy", "d MMM yy", "MMM d, yyyy", "d/MMM/yyyy", "d/MMM/yy",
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
