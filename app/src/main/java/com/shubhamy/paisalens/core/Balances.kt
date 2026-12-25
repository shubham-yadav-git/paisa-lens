package com.shubhamy.paisalens.core

import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/** One stored record that said what was left in an account. */
data class BalanceObservation(val source: Source, val sender: String, val accountLast4: String?, val balancePaise: Long?, val timestamp: Long)

data class AccountBalance(val last4: String, val bank: String, val balancePaise: Long, val asOf: Long) {
    val isMealCard get() = Banks.isMealCard(bank)
    /** This account's transactions, all time (the balance itself is quoted by the bank, not a sum). */
    val drill get() = TxnFilter.account(last4, "$bank ••$last4")
}

data class BalancesView(
    /** Bank accounts with a recent balance, largest first. */
    val accounts: List<AccountBalance>,
    /** Pluxee / Zeta meal-card wallets, listed separately and left out of the total. */
    val mealCards: List<AccountBalance>,
    /** Accounts hidden because their newest balance is older than [Balances.STALE_DAYS]. */
    val staleCount: Int,
    val bankTotalPaise: Long,
    val cardDuesPaise: Long,
    /** Bank balances minus card dues; null when no bank balance is known. */
    val netWorthPaise: Long?,
) {
    val isEmpty get() = accounts.isEmpty() && mealCards.isEmpty()
}

/** Account balances and the net-worth line, from balances quoted in bank SMS. Mirrored in Balances.swift. */
object Balances {
    const val STALE_DAYS = 60
    private const val DAY = 86_400_000L

    /**
     * Newest record with a balance wins for each last4. [creditCards] are left out: a "Bal"
     * on a credit-card alert is the card's limit, not money in the bank. [hidden] accounts (the
     * user's "Hide this account") are left out of the list and the total.
     */
    fun compute(observations: List<BalanceObservation>, now: Long, creditCards: Set<String> = emptySet(), cardDuesPaise: Long = 0,
                hidden: Set<String> = emptySet()): BalancesView {
        val byAccount = observations.filter { it.accountLast4 != null && it.accountLast4 !in creditCards && it.accountLast4 !in hidden }.groupBy { it.accountLast4!! }
        val all = byAccount.mapNotNull { (last4, list) ->
            // Stable sort: among same-time rows (statement rows of one day) the last stored wins.
            val newest = list.filter { it.balancePaise != null }.sortedBy { it.timestamp }.lastOrNull() ?: return@mapNotNull null
            // Name the bank from an SMS sender; statement rows carry a file name instead.
            val sms = list.filter { it.source == Source.SMS }.maxByOrNull { it.timestamp }
            val bank = sms?.let { Banks.name(it.sender) } ?: "Account"
            AccountBalance(last4, bank, newest.balancePaise!!, newest.timestamp)
        }
        val fresh = all.filter { now - it.asOf <= STALE_DAYS * DAY }
        val banks = fresh.filter { !it.isMealCard }.sortedByDescending { it.balancePaise }
        val meal = fresh.filter { it.isMealCard }.sortedByDescending { it.balancePaise }
        val total = banks.sumOf { it.balancePaise }
        return BalancesView(banks, meal, all.size - fresh.size, total, cardDuesPaise,
            if (banks.isEmpty()) null else total - cardDuesPaise)
    }

    /** "today", "yesterday", "3 days ago": used as "as of …". */
    fun age(asOf: Long, now: Long, zone: ZoneId = ZoneId.systemDefault()): String {
        val days = ChronoUnit.DAYS.between(Instant.ofEpochMilli(asOf).atZone(zone).toLocalDate(), Instant.ofEpochMilli(now).atZone(zone).toLocalDate())
        return when {
            days <= 0 -> "today"
            days == 1L -> "yesterday"
            else -> "$days days ago"
        }
    }
}
