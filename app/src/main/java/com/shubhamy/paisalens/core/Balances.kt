package com.shubhamy.paisalens.core

import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/** One stored record that said what was left in an account. */
data class BalanceObservation(val source: Source, val sender: String, val accountLast4: String?, val balancePaise: Long?, val timestamp: Long)

data class AccountBalance(val last4: String, val bank: String, val balancePaise: Long, val asOf: Long,
                          /** Nickname or "HDFC ••1234". */
                          val name: String = "$bank ••$last4",
                          /** A wallet or meal card (by type or by bank). */
                          val walletLike: Boolean = Banks.isMealCard(bank)) {
    val isMealCard get() = walletLike
    /** This account's transactions (linked debit cards included), all time (the balance itself is quoted by the bank, not a sum). */
    val drill get() = TxnFilter.account(last4, name)
}

data class BalancesView(
    /** Bank accounts with a recent balance, largest first. */
    val accounts: List<AccountBalance>,
    /** Wallets and Pluxee / Zeta meal cards, listed separately and left out of the total. */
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
     *
     * With [book]: not-mine accounts, credit cards and loans are left out; a linked debit card's
     * balance quotes count as its account's (one balance, counted once); names and wallet / meal
     * types come from the user's accounts. A debit card not linked yet quotes the balance of an
     * account that is usually listed already, so it is left out while its bank has one.
     */
    fun compute(observations: List<BalanceObservation>, now: Long, creditCards: Set<String> = emptySet(), cardDuesPaise: Long = 0,
                hidden: Set<String> = emptySet(), book: AccountBook = AccountBook.EMPTY): BalancesView {
        val byAccount = observations.filter { o ->
            val l = o.accountLast4 ?: return@filter false
            l !in creditCards && l !in hidden && !book.isNotMine(l) && book.type(l).let { it != AccountType.CREDIT_CARD && it != AccountType.LOAN }
        }.groupBy { book.rootLast4(it.accountLast4)!! }.filterKeys { it !in hidden && !book.isNotMine(it) }
        val all = byAccount.mapNotNull { (last4, list) ->
            // Stable sort: among same-time rows (statement rows of one day) the last stored wins.
            val newest = list.filter { it.balancePaise != null }.sortedBy { it.timestamp }.lastOrNull() ?: return@mapNotNull null
            // Name the bank from an SMS sender; statement rows carry a file name instead.
            val sms = list.filter { it.source == Source.SMS }.maxByOrNull { it.timestamp }
            val acct = book.find(last4)
            val bank = acct?.bank ?: sms?.let { Banks.name(it.sender) } ?: "Account"
            AccountBalance(last4, bank, newest.balancePaise!!, newest.timestamp, acct?.shortName ?: "$bank ••$last4",
                acct?.type?.isWalletLike == true || Banks.isMealCard(bank))
        }
        val recent = all.filter { now - it.asOf <= STALE_DAYS * DAY }
        fun isCard(a: AccountBalance) = book.type(a.last4) == AccountType.DEBIT_CARD
        val banksWithAccount = recent.filter { !isCard(it) && !it.isMealCard }.mapTo(HashSet()) { it.bank }
        val fresh = recent.filter { !(isCard(it) && it.bank in banksWithAccount) }
        val banks = fresh.filter { !it.isMealCard }.sortedByDescending { it.balancePaise }
        val meal = fresh.filter { it.isMealCard }.sortedByDescending { it.balancePaise }
        val total = banks.sumOf { it.balancePaise }
        return BalancesView(banks, meal, all.size - recent.size, total, cardDuesPaise,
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
