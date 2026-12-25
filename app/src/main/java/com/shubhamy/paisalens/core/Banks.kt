package com.shubhamy.paisalens.core

/** Bank / card issuer names from SMS sender IDs. Mirrored in Banks.swift. */
object Banks {
    private val NAMES = mapOf(
        "HDFCBK" to "HDFC",
        "SBIUPI" to "SBI", "SBIINB" to "SBI", "CBSSBI" to "SBI",
        "SBICRD" to "SBI Card",
        "ICICIB" to "ICICI", "ICICIT" to "ICICI",
        "AXISBK" to "Axis",
        "KOTAKB" to "Kotak",
        "PNBSMS" to "PNB",
        "BOBTXN" to "Bank of Baroda",
        "CANBNK" to "Canara",
        "UNIONB" to "Union",
        "INDUSB" to "IndusInd",
        "YESBNK" to "Yes",
        "FEDBNK" to "Federal",
        "AUBANK" to "AU",
        "IDBIBK" to "IDBI",
        "BOIIND" to "Bank of India",
        "IDFCFB" to "IDFC FIRST",
        "PAYTMB" to "Paytm Payments Bank",
        "PLUXEE" to "Pluxee", "SODEXO" to "Pluxee",
        "ZETA" to "Zeta",
        "AMEXIN" to "Amex",
        "HSBCIN" to "HSBC",
        "ONECRD" to "OneCard",
        "RBLCRD" to "RBL",
    )

    private val MEAL_CARDS = setOf("Pluxee", "Zeta")

    /** Bank and issuer names for the account editor's picker. */
    val known: List<String> get() = (NAMES.values + listOf("Paytm", "Amazon Pay", "PhonePe", "Bajaj Finance")).distinct().sorted()

    /** Names as statements and UPI apps write them out in full, next to the short [known] ones. */
    private val LONG_NAMES = listOf(
        "State Bank of India", "HDFC Bank", "ICICI Bank", "Axis Bank", "Kotak Mahindra Bank", "Kotak Bank", "Punjab National Bank",
        "Bank of Baroda", "Canara Bank", "Union Bank of India", "IndusInd Bank", "Yes Bank", "Federal Bank", "AU Small Finance Bank",
        "IDBI Bank", "Bank of India", "IDFC FIRST Bank", "Paytm Payments Bank", "RBL Bank", "American Express", "Indian Bank",
        "Indian Overseas Bank", "Central Bank of India", "UCO Bank", "Bank of Maharashtra", "Punjab and Sind Bank",
        "India Post Payments Bank", "Airtel Payments Bank", "Standard Chartered", "DBS Bank", "Citibank", "Bandhan Bank",
        "Karnataka Bank", "South Indian Bank",
    )

    // Longest first, so "State Bank of India" goes before "Bank of India" can take part of it.
    private val ANY_NAME by lazy {
        val names = (LONG_NAMES + known).distinct().sortedByDescending { it.length }
            .joinToString("|") { n -> n.split(' ').joinToString("""\s+""") { Regex.escape(it) } }
        Regex("""(?<![A-Za-z])(?:$names)(?:\s+(?:bank|ltd|limited)(?![A-Za-z]))*(?![A-Za-z])""", RegexOption.IGNORE_CASE)
    }

    /** [text] with every bank / issuer name taken out. */
    fun removeNames(text: String): String = ANY_NAME.replace(text, " ")

    /** "VM-SBIUPI-S" -> "SBIUPI": drops the 2-letter operator prefix and the -S/-T/-P suffix. */
    fun clean(sender: String): String =
        sender.trim().uppercase().replace(Regex("""^[A-Z]{2}-"""), "").replace(Regex("""-[STP]$"""), "")

    /** "AD-HDFCBK" -> "HDFC"; unknown senders come back cleaned ("JD-JKBANK" -> "JKBANK"). */
    fun name(sender: String): String {
        val c = clean(sender)
        // Some phones store the header without the dash: "ADHDFCBK".
        return NAMES[c]
            // Longest known code the sender starts with: "ZETAAP" -> Zeta.
            ?: NAMES.keys.filter { c.startsWith(it) }.maxByOrNull { it.length }?.let { NAMES[it] }
            ?: c.takeIf { it.length == 8 }?.let { NAMES[it.drop(2)] }
            ?: c
    }

    /** Meal-card wallets (Pluxee/Sodexo, Zeta) are listed apart from bank accounts. */
    fun isMealCard(bankName: String): Boolean = bankName in MEAL_CARDS
}
