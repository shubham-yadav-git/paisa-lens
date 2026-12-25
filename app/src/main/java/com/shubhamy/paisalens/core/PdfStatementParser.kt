package com.shubhamy.paisalens.core

import java.time.ZoneId
import java.util.Locale

/**
 * Statement text extracted from a PDF (the extractor gives lines, not columns), turned into records.
 * Port of the iOS PdfStatementParser, plus the PhonePe statement layout.
 *
 * Bank layout: a row is a line (or a line plus its continuation lines) that starts with a date. The
 * amounts at the end of the row are read right to left: the last one is the running balance when the
 * statement has one. Direction comes from an explicit Dr/Cr marker, else from how the balance changed.
 * If neither is available the row is skipped and counted, never guessed.
 *
 * PhonePe layout: each transaction starts with "Dec 24, 2026", has a time, "Paid to X" / "Received
 * from X", an explicit DEBIT / CREDIT with a ₹ amount, then Transaction ID, UTR No. and "Paid by XX1234".
 */
object PdfStatementParser {

    // An optional serial-number / transaction-id column ("1  01/12/2026 …" ICICI, "S83145670 01/12/2026" PNB) before the date.
    private val LEAD_DATE = Regex("""^\s*(?:[A-Za-z]{0,3}\d{1,10}[.)]?\s+)?(\d{1,2}[/\-.]\d{1,2}[/\-.]\d{2,4}|\d{4}-\d{1,2}-\d{1,2}|\d{1,2}[ \-/][A-Za-z]{3}[ \-/]\d{2,4}|[A-Za-z]{3} \d{1,2}, \d{4})\b""")
    private val MONEY = Regex("""(?<![\w/.\-])(-?(?:\d{1,3}(?:,\d{2,3})+|\d+)\.\d{2})(?:\s*\(?(Dr|Cr|DR|CR|dr|cr)\)?)?(?![\w/])""")
    private val SECOND_DATE = Regex("""^\s*(\d{1,2}[/\-.]\d{1,2}[/\-.]\d{2,4}|\d{1,2}[ \-/][A-Za-z]{3}[ \-/]\d{2,4})\s+""")
    private val CREDIT_HINT = Regex("""\b(neft cr|imps cr|by transfer|by clg|salary|refund|reversal|interest|cashback|deposit|credited|received)\b|^(?:upi[-/])?cr[-/]""", RegexOption.IGNORE_CASE)
    private val OPENING = Regex("""opening balance|balance b/?f|brought forward""", RegexOption.IGNORE_CASE)
    private val CLOSING = Regex("""closing balance|closing bal\b|balance c/?f|carried forward""", RegexOption.IGNORE_CASE)
    private val SPACES = Regex("""\s+""")

    fun parse(fileName: String, text: String, accountLast4: String? = null, zone: ZoneId = ZoneId.systemDefault()): StatementImporter.Report {
        val lines = text.replace("\r\n", "\n").replace("\r", "\n").split("\n")
            .map { it.replace(SPACES, " ").trim() }.filter { it.isNotEmpty() }
        if (lines.any { GP_TXN_ID.containsMatchIn(it) } && lines.any { GP_DATE.containsMatchIn(it) }) {
            val gp = parseGooglePay(fileName, lines, accountLast4, zone)
            if (gp.records.isNotEmpty()) return gp
        }
        if (lines.any { PP_TYPE_AMOUNT.containsMatchIn(it) || PP_AMOUNT_TYPE.containsMatchIn(it) }) {
            val pp = parsePhonePe(fileName, lines, accountLast4, zone)
            if (pp.records.isNotEmpty()) return pp
        }
        return parseBank(fileName, lines, accountLast4, zone)
    }

    private fun parseBank(fileName: String, lines: List<String>, accountLast4: String?, zone: ZoneId): StatementImporter.Report {
        // Join continuation lines (narrations wrap) onto the row that started with a date.
        data class Row(val day: java.time.LocalDate, var rest: String)
        val rows = mutableListOf<Row>()
        var opening: Long? = null
        var summaryOpening: Long? = null
        var closing: Long? = null
        for ((li, line) in lines.withIndex()) {
            // "Closing balance 12,345.00" on its own line (a heading with "Opening Balance" is read below).
            if (CLOSING.containsMatchIn(line) && !OPENING.containsMatchIn(line) && LEAD_DATE.find(line) == null) {
                val v = MONEY.findAll(line).lastOrNull()?.let { StatementImporter.money(it.groupValues[1]) }
                if (v != null) { closing = kotlin.math.abs(v); continue }
            }
            if (OPENING.containsMatchIn(line)) {
                val v = MONEY.findAll(line).lastOrNull()?.let { StatementImporter.money(it.groupValues[1]) }
                if (v != null) {
                    if (rows.isEmpty()) { if (opening == null) opening = kotlin.math.abs(v) }
                    else if (summaryOpening == null) summaryOpening = kotlin.math.abs(v)
                    continue
                }
                // A summary heading ("Opening Balance  Dr Count  Cr Count …", HDFC) with its figures on
                // the next line: the first figure is the opening balance.
                val next = lines.getOrNull(li + 1)
                if (next != null && LEAD_DATE.find(next) == null) {
                    MONEY.find(next)?.let { StatementImporter.money(it.groupValues[1]) }?.let { if (summaryOpening == null) summaryOpening = kotlin.math.abs(it) }
                    // … and the last figure is the closing balance when the heading names it.
                    if (CLOSING.containsMatchIn(line) && closing == null) {
                        val figs = MONEY.findAll(next).toList()
                        if (figs.size >= 2) closing = StatementImporter.money(figs.last().groupValues[1])?.let { kotlin.math.abs(it) }
                    }
                }
            }
            val m = LEAD_DATE.find(line)
            val day = m?.let { StatementImporter.parseDate(it.groupValues[1]) }?.toLocalDate()
            if (m != null && day != null) {
                rows += Row(day, line.substring(m.range.last + 1).trim())
            } else if (rows.isNotEmpty() && MONEY.find(rows.last().rest) == null) {
                rows.last().rest += " $line"
            }
        }

        // Pass 1: amounts, balance and any explicit direction for each row.
        class Cand(val day: java.time.LocalDate, val rest: String, val desc: String, val amount: Long, val balance: Long?,
                   var direction: Direction?, val creditHint: Boolean)
        val cands = mutableListOf<Cand>()
        var skipped = 0
        val skippedLines = mutableListOf<String>()
        fun skipRow(day: java.time.LocalDate, rest: String) { skipped++; StatementImporter.keepSkipped(skippedLines, "${day.year}-${day.monthValue}-${day.dayOfMonth} $rest") }
        for ((day, rest0) in rows) {
            // Drop a value-date column right after the transaction date.
            var rest = rest0
            SECOND_DATE.find(rest)?.let { rest = rest.substring(it.range.last + 1) }
            val amounts = MONEY.findAll(rest).toList()
            val first = amounts.firstOrNull()
            if (first == null) { skipRow(day, rest0); continue }
            val desc = rest.substring(0, first.range.first).trim()
            var values = amounts.mapNotNull { m -> StatementImporter.money(m.groupValues[1])?.let { it to m.groupValues[2].lowercase() } }
            // "0.00" in the empty withdrawal/deposit column (ICICI): not the amount.
            if (values.size >= 3) values = values.dropLast(1).filter { it.first != 0L } + values.last()
            if (values.isEmpty()) { skipRow(day, rest0); continue }
            val amt = if (values.size >= 2) values[values.size - 2] else values[0]
            val balance = if (values.size >= 2) kotlin.math.abs(values.last().first) else null
            val direction = when {
                amt.second == "dr" || amt.first < 0 -> Direction.DEBIT
                amt.second == "cr" -> Direction.CREDIT
                else -> null
            }
            val amount = kotlin.math.abs(amt.first)
            if (amount <= 0) { skipRow(day, rest0); continue }
            cands += Cand(day, rest, desc, amount, balance, direction, CREDIT_HINT.containsMatchIn(desc))
        }

        // Pass 2: direction from the running balance. Statements are printed oldest-first or
        // newest-first; use whichever order makes more balances add up.
        fun fromBalance(prev: Long?, c: Cand): Direction? {
            val b = c.balance ?: return null
            if (prev == null) return null
            return when (b) { prev - c.amount -> Direction.DEBIT; prev + c.amount -> Direction.CREDIT; else -> null }
        }
        val n = cands.size
        val start = opening ?: summaryOpening
        val forward = (0 until n).map { i -> fromBalance(if (i == 0) start else cands[i - 1].balance, cands[i]) }
        val backward = (0 until n).map { i -> fromBalance(if (i == n - 1) null else cands[i + 1].balance, cands[i]) }
        val chosen = if (backward.count { it != null } > forward.count { it != null }) backward else forward
        val anyBalance = cands.any { it.balance != null }

        val records = mutableListOf<ParsedRecord>()
        for ((i, c) in cands.withIndex()) {
            val direction = c.direction ?: chosen[i] ?: if (!anyBalance && c.creditHint) Direction.CREDIT else null
            if (direction == null) { skipRow(c.day, c.rest); continue }
            val ts = c.day.atTime(StatementImporter.STATEMENT_HOUR, 0).atZone(zone).toInstant().toEpochMilli()
            // Same row text as iOS ("2026-12-24 …", no zero padding) so both apps hash a row alike.
            val rowText = "${c.day.year}-${c.day.monthValue}-${c.day.dayOfMonth} ${c.rest}"
            records += StatementImporter.record(fileName, c.desc, c.amount, direction, ts, null, accountLast4, c.balance, rowText)
        }
        return StatementImporter.withBalances(StatementImporter.Report(records, skipped, headerFound = rows.isNotEmpty(), skippedLines = skippedLines),
            explicitOpening = start, explicitClosing = closing)
    }

    // ---- PhonePe ----

    // The ₹ glyph sometimes extracts as nothing or as a stray character, so the currency token is optional.
    private const val PP_MONEY = """(?:₹|Rs\.?|INR|[^\s\d])?\s*((?:\d{1,3}(?:,\d{2,3})+|\d+)(?:\.\d{1,2})?)"""
    private val PP_TYPE_AMOUNT = Regex("""\b(DEBIT|CREDIT)\s*$PP_MONEY""")
    private val PP_AMOUNT_TYPE = Regex("""(?:₹|Rs\.?|INR)\s*((?:\d{1,3}(?:,\d{2,3})+|\d+)(?:\.\d{1,2})?)\s+(DEBIT|CREDIT)\b""")
    private val PP_DATE = Regex("""^([A-Z][a-z]{2}) (\d{1,2}),? (\d{4})\b""")
    private val PP_TIME = Regex("""\b(\d{1,2}):(\d{2})\s*([AaPp][Mm])\b""")
    private val PP_TXN_ID = Regex("""Transaction ID\s*:?\s*([A-Za-z0-9]{6,})""", RegexOption.IGNORE_CASE)
    private val PP_UTR = Regex("""UTR\s*(?:No\.?|Number)?\s*:?\s*(\d{9,})""", RegexOption.IGNORE_CASE)
    private val PP_ACCOUNT = Regex("""\b(?:Paid by|Debited from|Credited to)\s*:?\s*[Xx*]*(\d{4})\b""")
    private val PP_PARTY = Regex("""^(?:Paid to|Received from|Sent to|Payment to|Refund from|Transfer to|Transfer from)\s+(.+)$""", RegexOption.IGNORE_CASE)

    private fun parsePhonePe(fileName: String, lines: List<String>, accountLast4: String?, zone: ZoneId): StatementImporter.Report {
        // A transaction block runs from one "Dec 24, 2026" line to the next.
        val blocks = mutableListOf<MutableList<String>>()
        for (line in lines) {
            if (PP_DATE.containsMatchIn(line)) blocks += mutableListOf(line)
            else blocks.lastOrNull()?.add(line)
        }
        val records = mutableListOf<ParsedRecord>()
        var skipped = 0
        val skippedLines = mutableListOf<String>()
        for (block in blocks) {
            val text = block.joinToString(" ")
            val dm = PP_DATE.find(text)!!
            val day = StatementImporter.parseDate("${dm.groupValues[1]} ${dm.groupValues[2]}, ${dm.groupValues[3]}")?.toLocalDate()
            // The money line is the one with DEBIT/CREDIT and an amount; the description sits before it.
            val ta = PP_TYPE_AMOUNT.find(text)
            val at = if (ta == null) PP_AMOUNT_TYPE.find(text) else null
            if (day == null || (ta == null && at == null)) { skipped++; StatementImporter.keepSkipped(skippedLines, text); continue }
            val type = ta?.groupValues?.get(1) ?: at!!.groupValues[2]
            val amount = Amounts.toPaise((ta?.groupValues?.get(2) ?: at!!.groupValues[1]))
            if (amount == null || amount <= 0) { skipped++; StatementImporter.keepSkipped(skippedLines, text); continue }
            val direction = if (type == "DEBIT") Direction.DEBIT else Direction.CREDIT

            val time = PP_TIME.find(text)
            var hour = StatementImporter.STATEMENT_HOUR
            var minute = 0
            if (time != null) {
                val h = time.groupValues[1].toInt(); val mi = time.groupValues[2].toInt(); val ap = time.groupValues[3].lowercase()
                if (h in 1..12 && mi in 0..59) {
                    hour = when { ap == "pm" && h < 12 -> h + 12; ap == "am" && h == 12 -> 0; else -> h }
                    minute = mi
                }
            }
            val moneyStart = (ta ?: at)!!.range.first
            val desc = text.substring(dm.range.last + 1, moneyStart)
                .let { d -> time?.let { d.replace(it.value, " ") } ?: d }
                .replace(SPACES, " ").trim()
            val txnId = PP_TXN_ID.find(text)?.groupValues?.get(1)
            val utr = PP_UTR.find(text)?.groupValues?.get(1)
            // One PhonePe statement can cover several bank accounts: the one printed on the row wins.
            val acct = PP_ACCOUNT.find(text)?.groupValues?.get(1) ?: accountLast4
            val party = PP_PARTY.find(desc)?.groupValues?.get(1)?.trim()?.take(40) ?: desc.take(40).ifEmpty { null }

            val ts = day.atTime(hour, minute).atZone(zone).toInstant().toEpochMilli()
            val rowText = listOfNotNull("phonepe", txnId, "$day ${"%02d:%02d".format(Locale.ROOT, hour, minute)}", desc, type, "${amount / 100}.${"%02d".format(Locale.ROOT, amount % 100)}", utr).joinToString(" ")
            records += StatementImporter.record(fileName, desc, amount, direction, ts, utr, acct, null, rowText,
                channel = Channel.UPI, counterparty = party)
        }
        return StatementImporter.Report(records, skipped, headerFound = blocks.isNotEmpty(), skippedLines = skippedLines, upiApp = true)
    }

    // ---- Google Pay statement PDFs ----
    // Per transaction: "01 Jun, 2026", "08:21 PM", "Paid to X" / "Received from X" / "Self transfer to <bank> 2459",
    // "UPI Transaction ID: 615200307444", "Paid by <bank> 3531" (or "Paid to <bank> 2459" for money in), "₹11,000".
    // Lines may arrive in that order or regrouped by position ("01 Jun, 2026  Paid to X  ₹11,000").
    private val GP_DATE = Regex("""\b(\d{1,2}) ([A-Z][a-z]{2}),? (\d{4})\b""")
    private val GP_TIME = Regex("""\b(\d{1,2}):(\d{2})\s*([AaPp][Mm])\b""")
    private val GP_TXN_ID = Regex("""UPI Transaction ID\s*:?\s*(\d{9,})""", RegexOption.IGNORE_CASE)
    private val GP_AMOUNT = Regex("""(?:₹|Rs\.?|INR)\s*((?:\d{1,3}(?:,\d{2,3})+|\d+)(?:\.\s?\d{1,2})?)""")
    private val GP_KIND = Regex("""\b(Paid to|Received from|Self transfer to)\s+(.+?)(?=\s{2,}|\s+UPI Transaction ID|\s+(?:Paid by|Paid to)\s|\s+(?:₹|Rs)|\s+\d{1,2}:\d{2}\s*[AP]M|$)""", RegexOption.IGNORE_CASE)
    private val GP_OWN = Regex("""\b(Paid by|Paid to)\s+((?:(?!Paid |Received |UPI |₹).)+?)\s+(\d{4})\b(?!\d)""")
    private val GP_TRAILING_DIGITS = Regex("""\s+(\d{4})$""")
    private val GP_NOISE = Regex("""^(Transaction statement|Date & time|Page \d+ of \d+|Note:|received\. Any payments|Sent$|Received$)""")

    private fun parseGooglePay(fileName: String, lines: List<String>, accountLast4: String?, zone: ZoneId): StatementImporter.Report {
        val start = lines.indexOfFirst { it.startsWith("Date & time") }.let { if (it < 0) 0 else it + 1 }
        val blocks = mutableListOf<MutableList<String>>()
        for (line in lines.drop(start)) {
            if (GP_NOISE.containsMatchIn(line)) continue
            val dm = GP_DATE.find(line)
            if (dm != null && dm.range.first == 0) blocks += mutableListOf(line)
            else blocks.lastOrNull()?.add(line)
        }
        val records = mutableListOf<ParsedRecord>()
        var skipped = 0
        val skippedLines = mutableListOf<String>()
        for (block in blocks) {
            val text = block.joinToString("  ")
            val dm = GP_DATE.find(text)
            val day = dm?.let { StatementImporter.parseDate("${it.groupValues[1]} ${it.groupValues[2]} ${it.groupValues[3]}")?.toLocalDate() }
            val kind = GP_KIND.find(text)
            val amountM = GP_AMOUNT.find(text)
            val amount = amountM?.groupValues?.get(1)?.replace(" ", "")?.let { Amounts.toPaise(it) }
            if (day == null || kind == null || amount == null || amount <= 0) { skipped++; StatementImporter.keepSkipped(skippedLines, text); continue }
            val k = kind.groupValues[1].lowercase()
            val party = kind.groupValues[2].trim()
            val selfTransfer = k.startsWith("self")
            val direction = if (k.startsWith("received")) Direction.CREDIT else Direction.DEBIT
            // The user's own account for this row: "Paid by <bank> 3531" (money out) or "Paid to <bank> 2459" (money in),
            // never the counterparty's "Paid to X" at the start.
            val own = GP_OWN.findAll(text).firstOrNull { it.range.first != kind.range.first }
            val acct = own?.groupValues?.get(3) ?: accountLast4
            val bank = own?.groupValues?.get(2)?.trim()
            val time = GP_TIME.find(text)
            var hour = StatementImporter.STATEMENT_HOUR
            var minute = 0
            if (time != null) {
                val h = time.groupValues[1].toInt(); val mi = time.groupValues[2].toInt(); val ap = time.groupValues[3].lowercase()
                if (h in 1..12 && mi in 0..59) {
                    hour = when { ap == "pm" && h < 12 -> h + 12; ap == "am" && h == 12 -> 0; else -> h }
                    minute = mi
                }
            }
            val ref = GP_TXN_ID.find(text)?.groupValues?.get(1)
            // Self transfers name the destination account; "XX2459" lets the account rules link it as your own transfer.
            val target = if (selfTransfer) GP_TRAILING_DIGITS.find(party)?.groupValues?.get(1) else null
            val desc = when {
                selfTransfer -> "Self transfer to ${GP_TRAILING_DIGITS.replace(party, "")} XX${target ?: ""}".trim()
                direction == Direction.CREDIT -> "Received from $party"
                else -> "Paid to $party"
            }
            val counterparty = if (selfTransfer) desc else party.take(40)
            val ts = day.atTime(hour, minute).atZone(zone).toInstant().toEpochMilli()
            val rowText = listOfNotNull("gpay", ref, "$day ${"%02d:%02d".format(Locale.ROOT, hour, minute)}", desc,
                bank?.let { "${if (direction == Direction.CREDIT) "to" else "by"} $it XX$acct" },
                "${amount / 100}.${"%02d".format(Locale.ROOT, amount % 100)}").joinToString(" ")
            records += StatementImporter.record(fileName, desc, amount, direction, ts, ref, acct, null, rowText,
                channel = Channel.UPI, counterparty = counterparty)
        }
        return StatementImporter.Report(records, skipped, headerFound = blocks.isNotEmpty(), skippedLines = skippedLines, upiApp = true)
    }
}
