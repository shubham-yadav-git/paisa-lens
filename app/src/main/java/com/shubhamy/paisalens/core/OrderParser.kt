package com.shubhamy.paisalens.core

/**
 * Parses an order confirmation the user shares into the app (email text, invoice text).
 * It becomes a [Source.ORDER] record that links to the matching payment and adds detail;
 * it is never counted as a second payment.
 */
object OrderParser {
    private val SHOPS = listOf("Amazon", "Flipkart", "Myntra", "Swiggy", "Zomato", "Blinkit", "Zepto", "BigBasket", "Nykaa", "Ajio", "Meesho", "JioMart", "Uber", "Ola", "MakeMyTrip", "IRCTC", "BookMyShow", "Tata CLiQ", "Croma", "Instamart")
    private const val NUM = """(\d{1,3}(?:,\d{2,3})+(?:\.\d{1,2})?|\d+(?:\.\d{1,2})?)"""
    private val TOTAL = Regex("""(?:order total|grand total|total amount|amount paid|total paid|total payable|net amount|bill total|you paid|total)\s*[:\-]?\s*(?:₹|rs\.?|inr)\s*$NUM""", RegexOption.IGNORE_CASE)
    private val ORDER_ID = Regex("""order\s*(?:id|no\.?|number|#)\s*[:#]?\s*([A-Z0-9\-]{6,})""", RegexOption.IGNORE_CASE)

    fun parse(text: String, timestamp: Long): ParsedRecord? {
        val clean = text.replace(Regex("""\s+"""), " ").trim()
        // Prefer the last "total" in the text: invoices list item prices before the grand total.
        val amount = TOTAL.findAll(clean).lastOrNull()?.groupValues?.get(1)?.let(Amounts::toPaise) ?: return null
        val shop = SHOPS.firstOrNull { clean.contains(it, ignoreCase = true) } ?: return null
        val orderId = ORDER_ID.find(clean)?.groupValues?.get(1)
        return ParsedRecord(
            source = Source.ORDER, sender = shop, timestamp = timestamp, amountPaise = amount, direction = Direction.DEBIT,
            counterparty = shop, ref = null,
            rawHash = rawHashOf(Source.ORDER, shop, 0, orderId ?: clean.take(500)),
            raw = clean.take(2000),
        )
    }
}
