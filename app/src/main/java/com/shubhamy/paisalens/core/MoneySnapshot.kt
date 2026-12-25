package com.shubhamy.paisalens.core

import java.time.Instant
import java.time.ZoneId

/** A hidden account or card, listed so it can be shown again. */
data class HiddenEntry(val key: String, val title: String)

/** Balances, cards and upcoming bills computed together (they depend on each other). */
data class MoneySnapshot(
    val balances: BalancesView,
    /** Credit cards the user hasn't hidden. */
    val cards: List<CardSummary>,
    /** Upcoming items, without skipped / not-a-bill ones and hidden cards. */
    val upcoming: List<UpcomingItem>,
    val hiddenAccounts: List<HiddenEntry> = emptyList(),
    val hiddenCards: List<HiddenEntry> = emptyList(),
    val hiddenUpcoming: List<Dismissals.HiddenItem> = emptyList(),
    /** The active dismissals, for reminders. */
    val dismissed: Dismissals.Active = Dismissals.Active.NONE,
) {
    companion object {
        val EMPTY = MoneySnapshot(Balances.compute(emptyList(), 0), emptyList(), emptyList())

        fun of(txns: List<TxnView>, events: List<CardEvent>, balanceRows: List<BalanceObservation>, now: Long, zone: ZoneId = ZoneId.systemDefault(),
               dismissals: List<Dismissal> = emptyList(), book: AccountBook = AccountBook.EMPTY, paysCard: Map<Long, String> = emptyMap()): MoneySnapshot {
            val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
            val active = Dismissals.Active(dismissals, today)
            val allCards = Cards.summaries(events, txns, now, zone, paysCard).map { c -> c.copy(nickname = book.find(c.last4)?.nickname) }
            // Not-mine cards are left out like hidden ones (dues, Upcoming, reminders), but stay listed under My accounts.
            val cards = allCards.filter { !active.cardHidden(it.last4) && !book.isNotMine(it.last4) }
            val hiddenAccounts = active.list.filter { it.kind == DismissalKind.HIDE_ACCOUNT }.map { it.key.removePrefix("acct:") }
            // Every card stays in the credit-card set: a hidden card's "Bal" (its limit) must not become a bank balance.
            val balances = Balances.compute(balanceRows, now, allCards.map { it.last4 }.toSet(), Cards.dues(cards), hiddenAccounts.toSet(), book)
            val recurring = Insights(zone).recurring(txns)
            val upcoming = Upcoming.build(recurring, txns, cards, today, zone).filter { !active.hides(it) }

            val names = HashMap<String, String>()
            txns.forEach { names.putIfAbsent(Dismissals.merchantKey(it.merchant), it.merchant) }
            recurring.forEach { names[Dismissals.merchantKey(it.merchant)] = it.merchant }
            allCards.forEach { names[Dismissals.cardKey(it.last4)] = "${it.billTitle} ••${it.last4}" }
            val bankOf = balanceRows.filter { it.source == Source.SMS && it.accountLast4 != null }.sortedBy { it.timestamp }
                .associate { it.accountLast4!! to Banks.name(it.sender) }
            return MoneySnapshot(
                balances, cards, upcoming,
                hiddenAccounts = hiddenAccounts.map { HiddenEntry(Dismissals.accountKey(it), book.find(it)?.shortName ?: "${bankOf[it] ?: "Account"} ••$it") },
                hiddenCards = active.list.filter { it.kind == DismissalKind.HIDE_CARD }.map { d ->
                    val last4 = d.key.removePrefix("card:")
                    HiddenEntry(d.key, allCards.firstOrNull { it.last4 == last4 }?.title ?: "Card ••$last4")
                },
                hiddenUpcoming = Dismissals.hiddenUpcoming(active, names),
                dismissed = active,
            )
        }
    }
}
