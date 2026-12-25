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
