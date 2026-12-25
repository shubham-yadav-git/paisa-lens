package com.shubhamy.paisalens.core

object Amounts {
    /** Currency marker followed by an Indian- or western-grouped number. */
    private const val NUM = """(\d{1,3}(?:,\d{2,3})+(?:\.\d{1,2})?|\d+(?:\.\d{1,2})?)"""
    val CURRENCY_AMOUNT = Regex("""(?:rs\.?|inr|₹)\s*[:.]?\s*$NUM""", RegexOption.IGNORE_CASE)
    val AMOUNT_THEN_CURRENCY = Regex("""$NUM\s*(?:rs\.?|inr|₹)""", RegexOption.IGNORE_CASE)

    /** "1,23,456.5" -> 12345650 paise. Returns null for blanks/garbage. */
    fun toPaise(number: String): Long? {
        val clean = number.replace(",", "").replace(" ", "").trim()
        if (clean.isEmpty()) return null
        val parts = clean.split(".")
        if (parts.size > 2) return null
        val rupees = parts[0].ifEmpty { "0" }.toLongOrNull() ?: return null
        val paise = when {
            parts.size == 1 -> 0L
            parts[1].isEmpty() -> 0L
            parts[1].length == 1 -> parts[1].toLong() * 10
            else -> parts[1].take(2).toLongOrNull() ?: return null
        }
        return rupees * 100 + paise
    }

    /** First currency-marked amount in the text, in paise. */
    fun firstAmount(text: String): Long? =
        CURRENCY_AMOUNT.find(text)?.groupValues?.get(1)?.let(::toPaise)
            ?: AMOUNT_THEN_CURRENCY.find(text)?.groupValues?.get(1)?.let(::toPaise)

    fun format(paise: Long): String {
        val neg = paise < 0
        val abs = kotlin.math.abs(paise)
        val rupees = abs / 100
        val p = abs % 100
        val s = rupees.toString()
        // Indian grouping: last 3 digits, then groups of 2.
        val grouped = if (s.length <= 3) s else {
            val head = s.dropLast(3)
            head.reversed().chunked(2).joinToString(",").reversed() + "," + s.takeLast(3)
        }
        val body = if (p == 0L) grouped else "$grouped.${"%02d".format(p)}"
        return (if (neg) "-₹" else "₹") + body
    }
}
