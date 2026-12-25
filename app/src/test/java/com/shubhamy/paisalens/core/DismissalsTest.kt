package com.shubhamy.paisalens.core

import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

class DismissalsTest {
    private val zone = ZoneId.of("Asia/Kolkata")
    private val today = LocalDate.of(2026, 12, 25)
    private val now = ZonedDateTime.of(today.atTime(12, 0), zone).toInstant().toEpochMilli()
    private val DAY = 86_400_000L
    private var id = 0L

    private fun monthly(merchant: String, paise: Long, lastDaysAgo: Int) = (0 until 4).map { i ->
        TxnView(++id, paise, Direction.DEBIT, Kind.PAYMENT, Category.ENTERTAINMENT, merchant, now - (lastDaysAgo + i * 30) * DAY, counterparty = merchant)
    }

    private val txns = monthly("Netflix", 649_00, 29) + monthly("Airtel", 1_499_00, 15)
    private val events = listOf(CardEvent(CardEventType.STATEMENT, "4002", "ICICI", 23_456_00, 1_200_00, today.plusDays(2), now - 18 * DAY))
    private val rows = listOf(
        BalanceObservation(Source.SMS, "AD-HDFCBK", "1234", 42_000_00, now - 2 * DAY),
        BalanceObservation(Source.SMS, "AD-SBIINB", "9876", 8_000_00, now - 2 * DAY),
        BalanceObservation(Source.SMS, "AD-ICICIT", "4002", 1_02_218_00, now - DAY), // "Avl Lmt" on a card alert
    )

    private fun snap(vararg d: Dismissal) = MoneySnapshot.of(txns, events, rows, now, zone, d.toList())
    private fun reminders(s: MoneySnapshot) = BillReminders.due(s.cards, s.upcoming, today, s.dismissed).map { it.key }
    private fun item(s: MoneySnapshot, title: String) = s.upcoming.single { it.title == title }

    @Test fun baseline() {
        val s = snap()
        assertEquals(listOf("Netflix", "ICICI card bill", "Airtel"), s.upcoming.map { it.title })
        assertEquals(2, reminders(s).size)
        assertEquals(50_000_00L - 23_456_00, s.balances.netWorthPaise)
        assertEquals(listOf("1234", "9876"), s.balances.accounts.map { it.last4 }.sorted())
    }

    @Test fun keys() {
        val s = snap()
        val n = item(s, "Netflix")
        assertEquals("netflix", Dismissals.itemKey(n))
        assertEquals("netflix@${n.date.toEpochDay()}", Dismissals.skipKey(n))
        assertEquals("card:4002", Dismissals.itemKey(item(s, "ICICI card bill")))
        assertEquals("acct:1234", Dismissals.accountKey("1234"))
        // A name with no letters still gets its own key instead of hiding every such merchant.
        assertEquals("1234567", Dismissals.merchantKey("1234567"))
    }

    @Test fun skipHidesOnlyThatOccurrenceAndExpires() {
        val n = item(snap(), "Netflix")
        val skip = Dismissals.skip(n, now)
        assertEquals(n.date.toEpochDay() + 7, skip.untilEpochDay)
        val s = snap(skip)
        assertEquals(listOf("ICICI card bill", "Airtel"), s.upcoming.map { it.title })
        assertFalse(reminders(s).any { "netflix" in it })
        assertEquals(listOf("Netflix"), s.hiddenUpcoming.map { it.title })
        assertTrue(s.hiddenUpcoming.single().detail.startsWith("Skipped once"))
        // The next month's occurrence is not skipped.
        val next = n.copy(date = n.date.plusDays(30))
        assertFalse(s.dismissed.hides(next))
        // Still active on its last day, gone the day after.
        assertTrue(skip.activeOn(n.date.plusDays(7)))
        assertFalse(skip.activeOn(n.date.plusDays(8)))
        assertTrue(Dismissals.Active(listOf(skip), n.date.plusDays(8)).list.isEmpty())
    }

    @Test fun notABillRemovesMerchantFromUpcomingAndReminders() {
        val s = snap(Dismissals.notBill(item(snap(), "Netflix"), now))
        assertFalse(s.upcoming.any { it.title == "Netflix" })
        assertFalse(reminders(s).any { "netflix" in it })
        assertEquals("Not a regular bill", s.hiddenUpcoming.single().detail)
        assertEquals("Netflix", s.hiddenUpcoming.single().title)
    }

    @Test fun skipOrNotABillOnACardBillSilencesItsReminder() {
        val card = item(snap(), "ICICI card bill")
        for (d in listOf(Dismissals.skip(card, now), Dismissals.notBill(card, now))) {
            val s = snap(d)
            assertFalse(s.upcoming.any { it.isCard })
            assertFalse(reminders(s).any { it.startsWith("card|4002") })
            assertEquals(1, s.cards.size)                       // the card itself stays
            assertEquals("ICICI card bill ••4002", s.hiddenUpcoming.single().title)
        }
    }

    @Test fun hideCardRemovesItEverywhereButKeepsItOutOfBankAccounts() {
        val s = snap(Dismissals.hideCard("4002", now))
        assertTrue(s.cards.isEmpty())
        assertFalse(s.upcoming.any { it.isCard })
        assertFalse(reminders(s).any { it.startsWith("card|") })
        assertEquals(0L, s.balances.cardDuesPaise)
        assertEquals(50_000_00L, s.balances.netWorthPaise)
        assertFalse(s.balances.accounts.any { it.last4 == "4002" })
        assertEquals(listOf(HiddenEntry("card:4002", "ICICI ••4002")), s.hiddenCards)
        assertTrue(s.hiddenUpcoming.isEmpty())
    }

    @Test fun hideAccountRemovesItFromBalancesAndNetWorth() {
        val s = snap(Dismissals.hideAccount("9876", now))
        assertEquals(listOf("1234"), s.balances.accounts.map { it.last4 })
        assertEquals(42_000_00L, s.balances.bankTotalPaise)
        assertEquals(42_000_00L - 23_456_00, s.balances.netWorthPaise)
        assertEquals(listOf(HiddenEntry("acct:9876", "SBI ••9876")), s.hiddenAccounts)
        // Hiding every account: no net worth, but the hidden one is still listed.
        val all = snap(Dismissals.hideAccount("9876", now), Dismissals.hideAccount("1234", now))
        assertNull(all.balances.netWorthPaise)
        assertEquals(2, all.hiddenAccounts.size)
    }
}
