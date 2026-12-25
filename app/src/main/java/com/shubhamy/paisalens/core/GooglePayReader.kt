package com.shubhamy.paisalens.core

import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

/**
 * Google Pay statement PDFs (the Swift twin is GooglePayReader.swift: same rules, same row text).
 *
 * A transaction starts at a line beginning with a date and runs to the next one. It may arrive one field
 * per line, regrouped by position, or all on one line. Each field that is recognised (date, time, id,
 * amount, own account) is cut out of the text, so its digits can't be read a second time as something else.
 *
 * Patterns use [0-9] and literal spaces, never \d or \s: Java, Android's ICU and NSRegularExpression
 * disagree about what those match. [clean] turns every odd space into a plain one first.
 */
object GooglePayReader {

    private const val CUT = "\u0001"
    private fun rx(p: String) = Regex(p, RegexOption.IGNORE_CASE)

    private const val MONTH = "(?:Jan(?:uary)?|Feb(?:ruary)?|Mar(?:ch)?|Apr(?:il)?|May|June?|July?|Aug(?:ust)?|Sep(?:t(?:ember)?)?|Oct(?:ober)?|Nov(?:ember)?|Dec(?:ember)?)"
    private const val DATE = "(?<![0-9])(?:[0-9]{1,2}[ \\-]?$MONTH\\.?,?[ \\-]?[0-9]{4}|$MONTH\\.? ?[0-9]{1,2}, ?[0-9]{4}|[0-9]{1,2}/[0-9]{1,2}/[0-9]{4}|[0-9]{1,2}-[0-9]{1,2}-[0-9]{4}|[0-9]{4}-[0-9]{2}-[0-9]{2})(?![0-9])"
    // Case-sensitive on purpose: "8:21 Amit" is not a.m., "08:21PMPaid" (spaces lost) is p.m.
    private const val CLOCK = "(?<![0-9:])(?:[01]?[0-9]|2[0-3]):[0-5][0-9](?::[0-5][0-9])?(?: ?[AaPp]\\.?[Mm]\\.?(?![a-z]))?(?![0-9])"
    private val TIME = Regex(CLOCK)
    private val TIME_PARTS = Regex("([0-9]{1,2}):([0-9]{2})(?::[0-9]{2})?(?: ?([AaPp]))?")
    private val PURE_TIME = Regex("^$CLOCK$")
    private val DATE_RX = rx(DATE)
    private val ANCHOR = rx("^(?:$CLOCK[ ,|\\-]*)?$DATE")
    private val PERIOD = rx("$DATE ?(?:-|–|—|to) ?$DATE")
    private val DANGLING_PERIOD = rx("^$DATE ?(?:-|–|—|to)$")
    private val ONLY_DATE = rx("^$DATE$")
    private val DASH = rx("^(?:-|–|—|to)$")

    private val PAGE = rx("(?<![A-Za-z])Page ?[0-9]{1,3} ?(?:of|/) ?[0-9]{1,3}(?![0-9])")
    private val TITLE = rx("^Transaction ?statement(?: ?period)?$")
    private val COLUMNS = rx("^(?:Date ?(?:&|and) ?time.*|Date .*Amount|Transaction ?details(?: ?Amount)?|Amount)$")
    private val NOTE = rx("^Note ?: ?(?:This|The) ?statement")
    private val NOTE_TAIL = rx("^received\\. Any payments")
    private val EMAIL = rx("[A-Za-z0-9._%+\\-]+@[A-Za-z0-9\\-]+\\.[A-Za-z]{2,}")
    private val PHONE = Regex("^(?:\\+91[ \\-]?)?[6-9][0-9]{9}$")

    private const val NUM = "(?:[0-9]{1,3}(?:,[0-9]{2,3})+|[0-9]+)(?:\\. ?[0-9]{1,2})?"
    private const val SIGN = "[+\\-−–]"
    // ₹ and its spellings; then what the glyph turns into when the font can't be read.
    private val MARKED = rx("($SIGN)? ?(?:₹|₨|(?<![A-Za-z])(?:Rs\\.?|INR)) ?($SIGN)? ?($NUM)(?![0-9]|,[0-9])")
    private val GLYPH = Regex("($SIGN)? ?(?<![A-Za-z])(?:`|Ò|\uFFFD|\\?) ?($SIGN)? ?($NUM)(?![0-9A-Za-z]|,[0-9])")
    private val BARE = Regex("^($SIGN)? ?($NUM)$")
    private val TRAILING = Regex("(?<= )($SIGN)? ?($NUM)$")

    private val ID_WORDS = "(?:Transaction ?ID|Txn ?ID|Ref(?:erence)?\\.?(?: ?(?:No|Number))?\\.?|UTR(?: ?(?:No|Number))?\\.?)"
    private val ID_LABEL = rx("(?:(?<![A-Za-z])(?:Google ?)?|UPI ?)(?:UPI ?)?$ID_WORDS(?![a-z])")
    private val TRANSACTION_LABEL = rx("(?:Transaction|Txn) ?ID")
    private val ID_VALUE = Regex("^ ?[.:#\\-]{0,2} ?([0-9]{9,}|[A-Za-z0-9_\\-]{6,})")
    private val ID_ALONE = Regex("^[.:#]? ?([A-Za-z0-9_\\-]{6,})$")

    private enum class Phrase(val lead: String, val direction: Direction, val pattern: Regex) {
        SELF_TO("Self transfer to", Direction.DEBIT, rx("^Self[ \\-]?transfer ?to")),
        SELF_FROM("Self transfer from", Direction.CREDIT, rx("^Self[ \\-]?transfer ?from")),
        REFUND("Refund from", Direction.CREDIT, rx("^Refund(?:ed)?(?: ?received)? ?(?:from|by)")),
        RECEIVED("Received from", Direction.CREDIT, rx("^(?:Money ?)?Received ?from")),
        CASHBACK("Cashback from", Direction.CREDIT, rx("^(?:Cash ?back|Rewards?)(?: ?received)?(?: ?from|(?=$|[ :\\-(]))")),
        SENT("Sent to", Direction.DEBIT, rx("^(?:Money ?)?Sent ?to")),
        PAID("Paid to", Direction.DEBIT, rx("^(?:Paid|Payment) ?to")),
        VIA("Paid via", Direction.DEBIT, rx("^Paid ?via"));

        /** Wins over a later "Paid to <bank> 2459", which on these rows is the user's own account. */
        val overrides get() = this == SELF_TO || this == SELF_FROM || this == REFUND || this == RECEIVED
    }

    private val OWN = rx("^(?:Paid ?by|Paid ?via|Paid ?to|Debited ?from|Credited ?to|Received ?in)")
    private val OWN_DIGITS = rx("^ ?:? ?(.*?)[ \\-]?(?:[Xx*•]{2,}[ \\-]?)?(?<![0-9,.])[0-9]*([0-9]{4})(?![0-9]|[,.][0-9])")
    private val NO_ACCOUNT_BANK = rx("wallet|balance|UPI ?Lite")
    private const val STATUS_WORD = "(?:Failed|Pending|Declined|Cancelled|Canceled|Expired|Reversed)"
    private val STATUS_ALONE = rx("^(?:Status ?:? ?)?(?:(?:Payment|Transaction) )?$STATUS_WORD(?: payment| transaction)?$")
    private val STATUS_SENTENCE = rx("^(?:This )?(?:Payment|Transaction) (?:has )?$STATUS_WORD(?![a-z])")
    private val STATUS_BRACKET = rx("[(\\[](?:Payment |Transaction )?$STATUS_WORD[)\\]]")
    private val STATUS_LAST = Regex("[^ ] (?:Failed|Pending|Declined|Cancelled|Canceled|Expired|Reversed|FAILED|PENDING)$")
    private val SELF_TARGET = Regex("(?:[Xx*•]{2,})?(?<![0-9])([0-9]{4})$")
    private val BILL_SUFFIX = rx(" ?\\((?:Bill ?payment|Recharge|Mobile recharge)(?: ?/ ?(?:Bill ?payment|Recharge))?\\)$")
    private val CASHBACK_PARTY = rx("cash ?back|(?<![a-z])rewards?(?![a-z])")

    /** Drops invisible characters, turns every kind of space into one plain space, trims. */
    fun clean(line: String): String {
        val b = StringBuilder(line.length)
        var space = false
        for (c in line) {
            val n = c.code
            if (n == 0xAD || n in 0x200B..0x200F || n in 0x202A..0x202E || n in 0x2060..0x2064 || n == 0xFEFF || n == 1) continue
            if (n == 0x20 || n in 9..13 || n == 0x85 || n == 0xA0 || n == 0x1680 || n in 0x2000..0x200A || n == 0x2028 || n == 0x2029 || n == 0x202F || n == 0x205F || n == 0x3000) {
                space = b.isNotEmpty()
                continue
            }
            if (space) { b.append(' '); space = false }
            b.append(c)
        }
        return b.toString()
    }

    // ---- page furniture and blocks ----

    private class Layout(val blocks: List<List<String>>, val header: List<String>)

    private fun startsWithPhrase(s: String) = Phrase.entries.any { it.pattern.containsMatchIn(s) }

    private fun layout(lines: List<String>): Layout {
        val firstColumns = lines.indexOfFirst { COLUMNS.containsMatchIn(it) }
        // A dated payment above the first column header means that header isn't where the table starts.
        // (The two ends of a period printed on separate lines, "01 June 2026" "-" "30 June 2026", are not one.)
        val rowAbove = firstColumns > 0 && (0 until firstColumns).any { i ->
            ANCHOR.containsMatchIn(lines[i]) && !PERIOD.containsMatchIn(lines[i]) && !DANGLING_PERIOD.containsMatchIn(lines[i]) &&
                !DASH.containsMatchIn(lines.getOrElse(i - 1) { "" }) && !DASH.containsMatchIn(lines.getOrElse(i + 1) { "" })
        }
        val start = if (firstColumns < 0 || rowAbove) 0 else firstColumns + 1
        // Page-one title lines (owner name, phone, email) are repeated on later pages. Never an amount, date or time.
        val repeated = lines.take(start).filter { l ->
            l.any { it.isLetter() } && !MARKED.containsMatchIn(l) && !GLYPH.containsMatchIn(l) && !DATE_RX.containsMatchIn(l) &&
                !TIME.containsMatchIn(l) && !startsWithPhrase(l) && !BARE.containsMatchIn(l)
        }.toSet()

        val body = mutableListOf<String>()
        var note = false
        var periodOpen = false
        for (raw in lines.drop(start)) {
            var line = raw
            if (periodOpen) { periodOpen = false; if (ONLY_DATE.containsMatchIn(line)) continue }
            if (DANGLING_PERIOD.containsMatchIn(line)) { periodOpen = true; continue }
            if (PERIOD.containsMatchIn(line)) continue
            val page = PAGE.find(line)
            if (page != null) { note = false; line = line.removeRange(page.range).trim() }
            if (TITLE.containsMatchIn(line) || COLUMNS.containsMatchIn(line)) { note = false; continue }
            if (NOTE.containsMatchIn(line)) { note = true; continue }
            if (note) { if (ANCHOR.containsMatchIn(line)) note = false else continue }
            if (line.isEmpty() || NOTE_TAIL.containsMatchIn(line) || line in repeated || PHONE.containsMatchIn(line)) continue
            if (EMAIL.containsMatchIn(line) && !ANCHOR.containsMatchIn(line) && !startsWithPhrase(line)) continue
            body += line
        }

        val anchors = body.indices.filter { ANCHOR.containsMatchIn(body[it]) }
        // Some layouts print the time above the date: decided once, from the first row.
        val timeFirst = anchors.isNotEmpty() && anchors[0] > 0 && PURE_TIME.containsMatchIn(body[anchors[0] - 1])
        val starts = anchors.map { if (timeFirst && it > 0 && PURE_TIME.containsMatchIn(body[it - 1])) it - 1 else it }
        val blocks = starts.indices.map { i -> body.subList(starts[i], if (i + 1 < starts.size) starts[i + 1] else body.size).toList() }
        val firstRow = lines.indexOfFirst { ANCHOR.containsMatchIn(it) && !PERIOD.containsMatchIn(it) && !DANGLING_PERIOD.containsMatchIn(it) }
        val headerEnd = if (start > 0) start else if (firstRow >= 0) firstRow else lines.size
        return Layout(blocks, lines.take(headerEnd))
    }

    private fun withoutDateTime(line: String) = TIME.replace(DATE_RX.replaceFirst(line, ""), "").trim(' ', ',', '|', '-')

    // ---- header totals ----

    private val TOTAL_LABEL = rx("(?<![A-Za-z])(Sent|Received)(?![A-Za-z])")
    private val TOTAL_FILLER = rx("Transaction ?statement ?period|(?<![A-Za-z])(?:Total|Money|Amount)(?![A-Za-z])|[|,():&+\\-−–]")
    private val TOTAL_AMOUNT = rx("(?:₹|₨|`|Ò|\uFFFD|\\?|(?<![A-Za-z])(?:Rs\\.?|INR))? ?($NUM)")

    /** "Sent ₹X" / "Received ₹Y" above the table, in any of the ways the two columns get extracted. */
    private fun totals(header: List<String>): Pair<Long?, Long?> {
        var sent: Long? = null
        var received: Long? = null
        val waiting = ArrayDeque<Boolean>() // true = sent
        for (line in header) {
            val period = PERIOD.containsMatchIn(line)
            var rest = PERIOD.replace(line, " ")
            val labels = TOTAL_LABEL.findAll(rest).map { it.value.equals("sent", ignoreCase = true) }.toList()
            rest = TOTAL_LABEL.replace(rest, " ")
            val amounts = TOTAL_AMOUNT.findAll(rest).mapNotNull { m ->
                val n = m.groupValues[1]
                if (n.length > 8 && ',' !in n) null else Amounts.toPaise(n)
            }.toList()
            rest = TOTAL_FILLER.replace(TOTAL_AMOUNT.replace(rest, " "), " ")
            if (rest.isNotBlank()) continue // prose, a name, a phone number with an email
            waiting.addAll(labels)
            if (period && waiting.isEmpty() && amounts.size == 2) { waiting.add(true); waiting.add(false) }
            for (a in amounts) {
                val isSent = waiting.removeFirstOrNull() ?: break
                if (isSent) { if (sent == null) sent = a } else if (received == null) received = a
            }
        }
        return sent to received
    }

    // ---- one transaction ----

    private class Found(val line: Int, val paise: Long, val sign: String, val range: IntRange)

    private fun paiseOf(number: String) = Amounts.toPaise(number.replace(" ", ""))

    /** The first marked amount that ends its column; else the first ("Paid to Rs 10 Store ₹250" is 250). */
    private fun findAmount(lines: List<String>, pattern: Regex): Found? {
        var first: Found? = null
        for ((i, l) in lines.withIndex()) for (m in pattern.findAll(l)) {
            val p = paiseOf(m.groupValues[3]) ?: continue
            val found = Found(i, p, m.groupValues[1].ifEmpty { m.groupValues[2] }, m.range)
            val after = l.substring(m.range.last + 1).trim()
            if (after.isEmpty() || after.startsWith(CUT)) return found
            if (first == null) first = found
        }
        return first
    }

    /** The pieces of a line between the fields cut out of it; a piece that is only punctuation is dropped. */
    private fun segments(line: String) = line.split(CUT).map { it.trim(' ') }.filter { s -> s.any { it !in " ,|·•" } }

    private fun cut(lines: MutableList<String>, i: Int, range: IntRange) { lines[i] = lines[i].replaceRange(range, CUT) }

    /** A number alone on its line, else the last word of the "Paid to" line (the amount column, currency sign lost). */
    private fun findBareAmount(lines: MutableList<String>, kindLine: Int, self: Boolean): Found? {
        var plain: Triple<Int, String, MatchResult>? = null
        var grouped: Triple<Int, String, MatchResult>? = null
        for ((i, l) in lines.withIndex()) for (seg in segments(l)) {
            val m = BARE.find(seg.trim(' ', ',', '|', '·', '•')) ?: continue
            val n = m.groupValues[2]
            if (',' in n || '.' in n) grouped = Triple(i, seg, m) else if (n.length <= 8) plain = Triple(i, seg, m)
        }
        val alone = grouped ?: plain
        if (alone != null) {
            val (i, seg, m) = alone
            val p = paiseOf(m.groupValues[2]) ?: return null
            val at = lines[i].lastIndexOf(seg)
            return Found(i, p, m.groupValues[1], at until at + seg.length)
        }
        if (kindLine < 0) return null
        val seg = segments(lines[kindLine]).firstOrNull { startsWithPhrase(it) } ?: return null
        val m = TRAILING.find(seg) ?: return null
        val n = m.groupValues[2]
        if (',' !in n && '.' !in n && n.length > 8) return null
        // "Self transfer to <bank> 2459": those digits are the account, unless an amount follows them.
        if (self && !SELF_TARGET.containsMatchIn(seg.substring(0, m.range.first).trim())) return null
        val p = paiseOf(n) ?: return null
        val at = lines[kindLine].indexOf(seg) + m.range.first
        return Found(kindLine, p, m.groupValues[1], at until at + m.value.length)
    }

    private class Row(
        val day: LocalDate, val time: Pair<Int, Int>?, val phrase: Phrase?, val direction: Direction, val amount: Long,
        val descParty: String, val party: String, val bank: String?, val account: String?, val ref: String?, val channel: Channel,
    )

    private sealed interface Outcome {
        class Read(val row: Row) : Outcome
        data object Status : Outcome
        class Unreadable(val reason: String) : Outcome
        data object Nothing : Outcome
    }

    private fun parseDay(s: String): LocalDate? {
        val words = Regex("[A-Za-z]+|[0-9]+").findAll(s).map { it.value }.toList()
        if (words.size != 3) return null
        val months = listOf("jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec")
        fun month(w: String) = if (w[0].isDigit()) w.toIntOrNull() else (months.indexOf(w.take(3).lowercase()) + 1).takeIf { it > 0 }
        val (y, m, d) = when {
            !words[0][0].isDigit() -> Triple(words[2], words[0], words[1])
            words[0].length == 4 -> Triple(words[0], words[1], words[2])
            else -> Triple(words[2], words[1], words[0])
        }
        return try { LocalDate.of(y.toInt(), month(m) ?: return null, d.toInt()) } catch (_: Exception) { null }
    }

    private fun read(block: List<String>): Outcome {
        val lines = block.toMutableList()
        val dateLine = lines.indexOfFirst { ANCHOR.containsMatchIn(it) }
        val dateMatch = DATE_RX.find(lines[dateLine])!!
        val day = parseDay(dateMatch.value)
        cut(lines, dateLine, dateMatch.range)

        var time: Pair<Int, Int>? = null
        // "8:21 PM" wins over a bare "24:00" that may be part of a name.
        val clocks = lines.indices.mapNotNull { i -> TIME.find(lines[i])?.let { i to it } }
        val clock = clocks.firstOrNull { it.second.value.any { c -> c == 'M' || c == 'm' } } ?: clocks.firstOrNull()
        if (clock != null) {
            val (i, m) = clock
            val p = TIME_PARTS.find(m.value)!!
            var h = p.groupValues[1].toInt()
            val ap = p.groupValues[3].lowercase()
            if (ap.isNotEmpty() && h in 1..12) h = h % 12 + if (ap == "p") 12 else 0
            time = h to p.groupValues[2].toInt()
            cut(lines, i, m.range)
        }

        // Ids first: their long digit runs must never look like an amount or an account.
        val hasId = BooleanArray(lines.size)
        var ref: String? = null
        var refIsBank = false
        for (i in lines.indices) {
            var from = 0
            while (true) {
                val label = ID_LABEL.find(lines[i], from) ?: break
                val bank = !label.value.contains("transaction", ignoreCase = true) && !label.value.contains("txn", ignoreCase = true) || label.value.contains("upi", ignoreCase = true)
                val after = lines[i].substring(label.range.last + 1)
                var value: String? = null
                var end = label.range.last + 1
                val v = ID_VALUE.find(after)
                if (v != null && v.groupValues[1].any { it in '0'..'9' }) {
                    value = v.groupValues[1]
                    end += v.range.last + 1
                } else if (i + 1 < lines.size && after.trim(' ', ':', '.', '#', '-').isEmpty()) {
                    val next = ID_ALONE.find(lines[i + 1])
                    if (next != null && next.groupValues[1].any { it in '0'..'9' }) { value = next.groupValues[1]; lines[i + 1] = CUT; hasId[i + 1] = true }
                }
                // "UTR" or "Ref" with no number is a word in a name ("Ref Cafe"), not a label.
                if (value == null && !TRANSACTION_LABEL.containsMatchIn(label.value)) { from = label.range.last + 1; continue }
                cut(lines, i, label.range.first until end)
                from = 0
                hasId[i] = true
                if (value != null && (ref == null || bank && !refIsBank)) { ref = value; refIsBank = bank }
            }
        }

        val marked = findAmount(lines, MARKED) ?: findAmount(lines, GLYPH)
        if (marked != null) cut(lines, marked.line, marked.range)

        // What the row is: the first phrase that starts a piece of text ("Received from" and friends win).
        var phrase: Phrase? = null
        var kindLine = -1
        var kindSegment = ""
        for ((i, l) in lines.withIndex()) for (seg in segments(l)) {
            val p = Phrase.entries.firstOrNull { it.pattern.containsMatchIn(seg) } ?: continue
            if (phrase == null || p.overrides && !phrase.overrides) { phrase = p; kindLine = i; kindSegment = seg }
        }

        // The user's own account: "Paid by <bank> 3531", or "Paid to <bank> 2459" on money in.
        val hasOwn = BooleanArray(lines.size)
        var bank: String? = null
        var account: String? = null
        var instrument = ""
        for (i in lines.indices) for (seg in segments(lines[i])) {
            if (i == kindLine && seg == kindSegment) continue
            val key = OWN.find(seg) ?: continue
            hasOwn[i] = true
            instrument += " $seg"
            val rest = seg.substring(key.range.last + 1)
            val d = OWN_DIGITS.find(rest)
            val at = lines[i].indexOf(seg)
            if (d != null && !NO_ACCOUNT_BANK.containsMatchIn(d.groupValues[1])) {
                if (account == null) {
                    account = d.groupValues[2]
                    bank = d.groupValues[1].trim(' ', '-', ':').ifEmpty { null }
                }
                cut(lines, i, at until at + key.range.last + 1 + d.range.last + 1)
            } else {
                val tail = TRAILING.find(seg)
                cut(lines, i, at until at + (tail?.range?.first ?: seg.length))
            }
        }

        val self = phrase == Phrase.SELF_TO || phrase == Phrase.SELF_FROM
        var amount = marked
        if (amount == null) {
            amount = findBareAmount(lines, kindLine, self)
            if (amount != null) {
                cut(lines, amount.line, amount.range)
                if (phrase != null && amount.line == kindLine) kindSegment = segments(lines[kindLine]).firstOrNull { phrase.pattern.containsMatchIn(it) } ?: kindSegment
            }
        }

        for (l in lines) for (seg in segments(l)) {
            val s = seg.trim(' ', '-', ':', '(', ')', '[', ']', '.', '!', ',', '|', '·', '•')
            if (STATUS_ALONE.containsMatchIn(s) || STATUS_SENTENCE.containsMatchIn(s) || STATUS_BRACKET.containsMatchIn(seg)) return Outcome.Status
        }
        // "Paid to X  Failed  ₹500" regrouped onto one line. Capitalised and last, so a name like "Pending Cafe" is safe.
        if (phrase != null && STATUS_LAST.containsMatchIn(kindSegment)) return Outcome.Status

        if (phrase == null && amount == null && ref == null && account == null) return Outcome.Nothing
        if (day == null) return Outcome.Unreadable("date")
        if (amount == null || amount.paise <= 0) return Outcome.Unreadable("amount")

        var descParty: String
        var party: String
        val direction: Direction
        if (phrase != null) {
            direction = phrase.direction
            // Only spaces (and a "Paid to:" colon) come off: the name is part of the row text that is hashed.
            val first = kindSegment.substring(phrase.pattern.find(kindSegment)!!.range.last + 1).trim(' ', '|').removePrefix(":").trim()
            descParty = first
            party = first
            // A long name wraps onto the next line or two.
            var j = kindLine + 1
            while (j < lines.size && j <= kindLine + 2 && !hasId[j] && !hasOwn[j] && (amount.line == kindLine || j <= amount.line)) {
                val segs = segments(lines[j])
                if (segs.isNotEmpty()) {
                    val s = segs.singleOrNull() ?: break
                    if (s.none { it.isLetter() } || startsWithPhrase(s) && phrase != Phrase.CASHBACK) break
                    party = "$party $s".trim()
                    if (descParty.isEmpty()) descParty = s
                }
                j++
            }
        } else {
            direction = when (amount.sign) { "" -> return Outcome.Unreadable("kind"); "+" -> Direction.CREDIT; else -> Direction.DEBIT }
            party = lines.flatMap { segments(it) }.firstOrNull { s -> s.any { it.isLetter() } } ?: return Outcome.Unreadable("kind")
            descParty = party
        }
        if (party.isEmpty() && phrase != Phrase.CASHBACK) return Outcome.Unreadable("kind")

        val channel = when {
            instrument.contains("card", ignoreCase = true) || phrase == Phrase.VIA && party.contains("card", ignoreCase = true) -> Channel.CARD
            instrument.contains("wallet", ignoreCase = true) -> Channel.WALLET
            else -> Channel.UPI
        }
        return Outcome.Read(Row(day, time, phrase, direction, amount.paise, descParty, party, bank, account, ref, channel))
    }

    // ---- the statement ----

    private fun record(fileName: String, row: Row, accountLast4: String?, zone: ZoneId): ParsedRecord {
        val self = row.phrase == Phrase.SELF_TO || row.phrase == Phrase.SELF_FROM
        val acct = row.account ?: accountLast4
        val desc: String
        val counterparty: String
        when {
            self -> {
                // Self transfers name the other account; "XX2459" lets the account rules link it as your own transfer.
                // A wrapped name joins in only when the account digits are on its second line.
                val full = if (SELF_TARGET.containsMatchIn(row.descParty) || !SELF_TARGET.containsMatchIn(row.party)) row.descParty.ifEmpty { row.party } else row.party
                val target = SELF_TARGET.find(full)
                val name = if (target == null) full else full.substring(0, target.range.first).trim()
                desc = listOfNotNull(row.phrase!!.lead, name.ifEmpty { null }, "XX${target?.groupValues?.get(1).orEmpty()}").joinToString(" ")
                counterparty = desc
            }
            row.phrase == null -> { desc = row.descParty; counterparty = row.party.take(40) }
            else -> {
                desc = if (row.descParty.isEmpty()) "Cashback" else "${row.phrase.lead} ${row.descParty}"
                val name = BILL_SUFFIX.replace(row.party, "").trim(' ', '-', '–', '·', '•', ',')
                counterparty = when {
                    row.phrase == Phrase.VIA && name.contains("card", ignoreCase = true) -> "Card payment"
                    name.isEmpty() -> "Cashback"
                    else -> name.take(40)
                }
            }
        }
        val hour = row.time?.first ?: StatementImporter.STATEMENT_HOUR
        val minute = row.time?.second ?: 0
        val ts = row.day.atTime(hour, minute).atZone(zone).toInstant().toEpochMilli()
        val own = if (row.account == null) null else listOfNotNull(if (row.direction == Direction.CREDIT) "to" else "by", row.bank, "XX$acct").joinToString(" ")
        val rowText = listOfNotNull("gpay", row.ref, "${row.day} ${"%02d:%02d".format(Locale.ROOT, hour, minute)}", desc, own,
            "${row.amount / 100}.${"%02d".format(Locale.ROOT, row.amount % 100)}").joinToString(" ")
        val r = StatementImporter.record(fileName, desc, row.amount, row.direction, ts, row.ref, acct, null, rowText,
            channel = row.channel, counterparty = counterparty)
        val kind = when {
            row.phrase == Phrase.REFUND -> Kind.REFUND
            row.phrase == Phrase.CASHBACK -> Kind.CASHBACK
            row.direction == Direction.CREDIT && CASHBACK_PARTY.containsMatchIn(row.party) -> Kind.CASHBACK
            else -> r.kind
        }
        return r.copy(kind = kind)
    }

    /** [lines] are already [clean]ed and non-empty. */
    fun parse(fileName: String, lines: List<String>, accountLast4: String?, zone: ZoneId): StatementImporter.Report {
        val layout = layout(lines)
        val records = mutableListOf<ParsedRecord>()
        val skippedLines = mutableListOf<String>()
        val statusLines = mutableListOf<String>()
        val reasons = mutableMapOf<String, Int>()
        var skipped = 0
        var status = 0
        var sent = 0L
        var received = 0L
        for (block in layout.blocks) {
            val text = block.joinToString("  ")
            when (val o = read(block)) {
                is Outcome.Read -> {
                    records += record(fileName, o.row, accountLast4, zone)
                    // Google Pay's totals leave out self transfers, both ways.
                    if (o.row.phrase != Phrase.SELF_TO && o.row.phrase != Phrase.SELF_FROM) {
                        if (o.row.direction == Direction.DEBIT) sent += o.row.amount else received += o.row.amount
                    }
                }
                Outcome.Status -> { status++; StatementImporter.keepSkipped(statusLines, text) }
                is Outcome.Unreadable -> { skipped++; reasons[o.reason] = (reasons[o.reason] ?: 0) + 1; StatementImporter.keepSkipped(skippedLines, text) }
                Outcome.Nothing -> {}
            }
        }
        val (expectedSent, expectedReceived) = totals(layout.header)
        return StatementImporter.Report(records, skipped, headerFound = layout.blocks.isNotEmpty(), skippedLines = skippedLines, upiApp = true,
            reader = READER, skippedStatus = status, statusLines = statusLines, skipReasons = reasons,
            expectedSentPaise = expectedSent, expectedReceivedPaise = expectedReceived, readSentPaise = sent, readReceivedPaise = received)
    }

    const val READER = "gpay"

    // ---- detection ----

    private val MENTION = rx("Google ?Pay")
    private val UPI_ID = rx("UPI ?(?:Transaction ?ID|Txn ?ID|Ref)")
    private val UPI_ID_VALUE = rx("UPI ?Transaction ?ID ?:? ?[0-9]{9,}")
    private val STATEMENT_TITLE = rx("Transaction ?statement")
    private val BANK = rx("(?:opening|closing) ?balance|withdrawal ?(?:amt|amount)|(?<![A-Za-z])IFSC|account ?statement|statement of account|^(?=.*(?<![A-Za-z])date)(?=.*(?<![A-Za-z])balance)")
    private val AMOUNT_AND_BALANCE = rx("[0-9]\\.[0-9]{2} ?(?:Dr|Cr)? [0-9,]*[0-9]\\.[0-9]{2} ?(?:Dr|Cr)?$")

    // Google Pay never marks an amount Dr or Cr.
    private val DR_CR = rx("[0-9]\\.[0-9]{2} ?\\(?(?:Dr|Cr)(?![a-z])")

    fun looksLikeBank(lines: List<String>) =
        lines.any { BANK.containsMatchIn(it) } || lines.count { ANCHOR.containsMatchIn(it) && AMOUNT_AND_BALANCE.containsMatchIn(it) } >= 2 ||
            lines.count { DR_CR.containsMatchIn(it) } >= 2

    /** The signature this reader has always accepted: a UPI Transaction ID and a dated line. */
    fun hasSignature(lines: List<String>) = lines.any { UPI_ID_VALUE.containsMatchIn(it) } && lines.any { DATE_RX.containsMatchIn(it) }

    /** Other signs of a Google Pay statement. Never true for something that looks like a bank statement. */
    fun looksLikeStatement(lines: List<String>): Boolean {
        if (looksLikeBank(lines)) return false
        val layout = layout(lines)
        val rows = layout.blocks.count { block -> block.any { l -> startsWithPhrase(withoutDateTime(l)) } }
        if (rows >= 3) return true
        if (rows == 0) return false
        val (sent, received) = totals(layout.header)
        return sent != null && received != null ||
            // The name counts in the title or the note only: a bank narration can wrap to "GOOGLE PAY/...".
            layout.header.any { MENTION.containsMatchIn(it) && !ANCHOR.containsMatchIn(it) } ||
            lines.any { NOTE.containsMatchIn(it) && MENTION.containsMatchIn(it) } ||
            lines.any { STATEMENT_TITLE.containsMatchIn(it) } && lines.any { UPI_ID.containsMatchIn(it) }
    }
}
