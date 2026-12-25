package com.shubhamy.paisalens.core

import java.io.BufferedReader
import java.nio.charset.Charset
import java.time.LocalDateTime
import java.time.ZoneOffset

/**
 * Streams a Google Takeout `.mbox` export one message at a time, so a large mailbox never has
 * to fit in memory. Only what [EmailParser] needs is extracted: sender, subject, date and the
 * readable body (text/plain preferred, text/html otherwise). Attachments are skipped.
 */
object Mbox {
    data class Email(val from: String?, val subject: String?, val dateMs: Long?, val body: String)

    /** Bytes kept per message: alert and order text sits at the top, attachments come later. */
    private const val MAX_MESSAGE_CHARS = 3_000_000
    private val I = RegexOption.IGNORE_CASE

    /** Calls [onEmail] for each message; returns how many were read. */
    fun read(reader: BufferedReader, onEmail: (Email) -> Unit): Int {
        var count = 0
        val sb = StringBuilder()
        var inMessage = false
        var truncated = false
        fun flush() {
            if (inMessage && sb.isNotEmpty()) { parseMessage(sb.toString())?.let(onEmail); count++ }
            sb.setLength(0); truncated = false
        }
        while (true) {
            val line = reader.readLine() ?: break
            if (line.startsWith("From ")) { flush(); inMessage = true; continue }
            if (!inMessage || truncated) continue
            // mboxrd escaping: ">From " -> "From ".
            sb.append(if (line.startsWith(">") && line.trimStart('>').startsWith("From ")) line.substring(1) else line).append('\n')
            if (sb.length > MAX_MESSAGE_CHARS) truncated = true
        }
        flush()
        return count
    }

    fun parseMessage(raw: String): Email? {
        val (headers, body) = splitHeaders(raw)
        if (headers.isEmpty()) return null
        val text = bodyText(headers, body) ?: return null
        return Email(
            from = headers["from"]?.let(::decodeWords),
            subject = headers["subject"]?.let(::decodeWords),
            dateMs = headers["date"]?.let(::parseDate),
            body = text,
        )
    }

    /** Lower-cased header names (first occurrence wins, folded lines joined) and the body. */
    fun splitHeaders(part: String): Pair<Map<String, String>, String> {
        val s = part.replace("\r\n", "\n")
        val end = s.indexOf("\n\n").let { if (it < 0) s.length else it }
        val map = LinkedHashMap<String, String>()
        var name: String? = null
        val value = StringBuilder()
        fun put() { name?.let { n -> if (n !in map) map[n] = value.toString().trim() }; name = null; value.setLength(0) }
        for (line in s.substring(0, end).split('\n')) {
            if (line.isNotEmpty() && (line[0] == ' ' || line[0] == '\t') && name != null) { value.append(' ').append(line.trim()); continue }
            put()
            val c = line.indexOf(':')
            if (c > 0) { name = line.substring(0, c).trim().lowercase(); value.append(line.substring(c + 1)) }
        }
        put()
        return map to (if (end + 2 <= s.length) s.substring(end + 2) else "")
    }

    private fun param(header: String?, key: String): String? =
        header?.let { Regex(""";\s*$key\s*=\s*(?:"([^"]*)"|([^;\s]+))""", I).find(it) }?.let { it.groupValues[1].ifEmpty { it.groupValues[2] } }

    /** Readable text of a (possibly multipart) entity: text/plain, else text/html. */
    private fun bodyText(headers: Map<String, String>, body: String, depth: Int = 0): String? {
        val type = headers["content-type"]?.substringBefore(';')?.trim()?.lowercase() ?: "text/plain"
        if (type.startsWith("multipart/") && depth < 6) {
            val boundary = param(headers["content-type"], "boundary") ?: return null
            val parts = body.split("--$boundary").drop(1).takeWhile { !it.startsWith("--") }
            var html: String? = null
            for (p in parts) {
                val (h, b) = splitHeaders(p.trimStart('\n'))
                val disp = h["content-disposition"]?.lowercase().orEmpty()
                if (disp.startsWith("attachment")) continue
                val t = h["content-type"]?.substringBefore(';')?.trim()?.lowercase() ?: "text/plain"
                if (t.startsWith("multipart/")) { bodyText(h, b, depth + 1)?.let { return it }; continue }
                if (t == "text/plain") return decode(h, b)
                if (t == "text/html" && html == null) html = decode(h, b)
            }
            return html
        }
        if (type != "text/plain" && type != "text/html") return null
        return decode(headers, body)
    }

    private fun charset(headers: Map<String, String>): Charset =
        param(headers["content-type"], "charset")?.let { runCatching { Charset.forName(it) }.getOrNull() } ?: Charsets.UTF_8

    private fun decode(headers: Map<String, String>, body: String): String {
        val cs = charset(headers)
        return when (headers["content-transfer-encoding"]?.trim()?.lowercase()) {
            "base64" -> runCatching { String(java.util.Base64.getMimeDecoder().decode(body.trim()), cs) }.getOrDefault("")
            "quoted-printable" -> String(quotedPrintable(body, qEncoding = false), cs)
            else -> body
        }
    }

    fun quotedPrintable(s: String, qEncoding: Boolean): ByteArray {
        val src = if (qEncoding) s.replace('_', ' ') else s.replace(Regex("""=\r?\n"""), "")
        val out = java.io.ByteArrayOutputStream(src.length)
        var i = 0
        while (i < src.length) {
            val c = src[i]
            if (c == '=' && i + 2 < src.length) {
                val hex = src.substring(i + 1, minOf(i + 3, src.length))
                val v = hex.toIntOrNull(16)
                if (hex.length == 2 && v != null) { out.write(v); i += 3; continue }
            }
            for (b in c.toString().toByteArray(Charsets.UTF_8)) out.write(b.toInt())
            i++
        }
        return out.toByteArray()
    }

    private val ENCODED_WORD = Regex("""=\?([^?]+)\?([BbQq])\?([^?]*)\?=""")

    /** RFC 2047 "=?UTF-8?B?...?=" words in headers. */
    fun decodeWords(h: String): String {
        val joined = h.replace(Regex("""\?=\s+=\?"""), "?==?")
        return ENCODED_WORD.replace(joined) { m ->
            val cs = runCatching { Charset.forName(m.groupValues[1]) }.getOrDefault(Charsets.UTF_8)
            val bytes = if (m.groupValues[2].equals("B", true)) runCatching { java.util.Base64.getMimeDecoder().decode(m.groupValues[3]) }.getOrNull()
                        else quotedPrintable(m.groupValues[3], qEncoding = true)
            bytes?.let { String(it, cs) } ?: m.value
        }.trim()
    }

    private val DATE = Regex("""(\d{1,2})\s+(jan|feb|mar|apr|may|jun|jul|aug|sep|oct|nov|dec)[a-z]*\s+(\d{2,4})\s+(\d{1,2}):(\d{2})(?::(\d{2}))?\s*([+-]\d{4}|gmt|ut|utc|z)?""", I)
    private val MONTHS = listOf("jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec")

    /** RFC 2822 date ("Tue, 24 Dec 2026 10:15:30 +0530 (IST)") to epoch millis. */
    fun parseDate(h: String): Long? {
        val m = DATE.find(h) ?: return null
        val g = m.groupValues
        var year = g[3].toInt(); if (year < 100) year += 2000
        val month = MONTHS.indexOf(g[2].lowercase().take(3)) + 1
        val zone = g[7].lowercase()
        val offsetSec = if (zone.startsWith("+") || zone.startsWith("-")) {
            val sign = if (zone[0] == '-') -1 else 1
            sign * (zone.substring(1, 3).toInt() * 3600 + zone.substring(3, 5).toInt() * 60)
        } else 0
        return runCatching {
            LocalDateTime.of(year, month, g[1].toInt(), g[4].toInt(), g[5].toInt(), g[6].ifEmpty { "0" }.toInt())
                .toInstant(ZoneOffset.ofTotalSeconds(offsetSec)).toEpochMilli()
        }.getOrNull()
    }
}
