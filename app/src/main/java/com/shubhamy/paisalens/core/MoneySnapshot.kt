package com.shubhamy.paisalens.core

import java.time.Instant
import java.time.ZoneId

/** Balances, cards and upcoming bills computed together (they depend on each other). */
data class MoneySnapshot(val balances: BalancesView, val cards: List<CardSummary>, val upcoming: List<UpcomingItem>) {
    companion object {
        val EMPTY = MoneySnapshot(Balances.compute(emptyList(), 0), emptyList(), emptyList())

        fun of(txns: List<TxnView>, events: List<CardEvent>, balanceRows: List<BalanceObservation>, now: Long, zone: ZoneId = ZoneId.systemDefault()): MoneySnapshot {
            val cards = Cards.summaries(events, txns, now, zone)
            val balances = Balances.compute(balanceRows, now, cards.map { it.last4 }.toSet(), Cards.dues(cards))
            val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
            val upcoming = Upcoming.build(Insights(zone).recurring(txns), txns, cards, today, zone)
            return MoneySnapshot(balances, cards, upcoming)
        }
    }
}
