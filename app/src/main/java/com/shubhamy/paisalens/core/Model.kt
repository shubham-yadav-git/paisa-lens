package com.shubhamy.paisalens.core

/** Where a raw record came from. */
enum class Source { SMS, NOTIFICATION, STATEMENT, ORDER, MANUAL }

enum class Direction { DEBIT, CREDIT;
    fun opposite() = if (this == DEBIT) CREDIT else DEBIT
}

enum class Channel { UPI, CARD, NETBANKING, ATM, WALLET, OTHER }

/** What the money movement means. Only [PAYMENT] debits count as spending. */
enum class Kind {
    PAYMENT,        // normal debit or credit
    REFUND,         // money back for an earlier purchase
    REVERSAL,       // failed/reversed payment credited back
    FAILED,         // failed attempt, no money moved
    CASHBACK,       // reward credit
    BILL_PAYMENT,   // credit-card bill / loan EMI paid from a bank account
    WALLET_TOPUP,   // money moved into a wallet (Paytm, Amazon Pay)
    CASH_WITHDRAWAL;

    /** "Bill payment", as on iOS. */
    val label get() = if (this == WALLET_TOPUP) "Wallet top-up" else name.lowercase().replace('_', ' ').replaceFirstChar { it.uppercase() }
}

/**
 * One parsed observation of a money movement: a single SMS, notification, statement row
 * or order. Several records can describe the same real transaction.
 * Amounts are always in paise to avoid floating point errors.
 */
data class ParsedRecord(
    val source: Source,
    val sender: String,            // SMS sender id, app package, file name
    val timestamp: Long,           // epoch millis
    val amountPaise: Long,
    val direction: Direction,
    val kind: Kind = Kind.PAYMENT,
    val channel: Channel = Channel.OTHER,
    val ref: String? = null,       // UPI UTR / RRN / bank reference
    val accountLast4: String? = null,
    val counterparty: String? = null, // merchant name or VPA
    val balancePaise: Long? = null,
    val rawHash: String,
    val raw: String,
) {
    /** Statement rows carry only a day (smarter-duplicates spec; iOS stores this per record). */
    val timeKnown: Boolean get() = source != Source.STATEMENT
}

fun String.sha256(): String {
    val md = java.security.MessageDigest.getInstance("SHA-256")
    return md.digest(toByteArray()).joinToString("") { "%02x".format(it) }
}

fun rawHashOf(source: Source, sender: String, timestamp: Long, text: String): String =
    "$source|$sender|$timestamp|$text".sha256()
