package com.shubhamy.paisalens.core

import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

class MoneyAssistantTest {
    private val zone = ZoneId.of("Asia/Kolkata")
    private val today = LocalDate.of(2026, 12, 25)
    private val now = ts(today)
    private val DAY = 86_400_000L
    private var id = 0L

    private fun ts(d: LocalDate, h: Int = 12) = ZonedDateTime.of(d.atTime(h, 0), zone).toInstant().toEpochMilli()
    private fun daysAgo(n: Int) = now - n * DAY
    private fun txn(paise: Long, dir: Direction, at: Long, kind: Kind = Kind.PAYMENT, last4: String? = null, cp: String = "Shop",
                    cat: Category = if (kind == Kind.BILL_PAYMENT) Category.CARD_BILL else Category.SHOPPING) =
        TxnView(++id, paise, dir, kind, cat, cp, at, accountLast4 = last4, counterparty = cp)

    // ---- bank names ----

    @Test fun bankNamesFromSenders() {
        assertEquals("HDFC", Banks.name("AD-HDFCBK"))
        assertEquals("SBI", Banks.name("VM-SBIUPI-S"))
        assertEquals("SBI", Banks.name("CBSSBI"))
        assertEquals("SBI Card", Banks.name("VM-SBICRD"))
        assertEquals("ICICI", Banks.name("JX-ICICIT-T"))
        assertEquals("Bank of Baroda", Banks.name("BOBTXN"))
        assertEquals("IDFC FIRST", Banks.name("AX-IDFCFB-P"))
        assertEquals("Pluxee", Banks.name("VM-SODEXO"))
        assertEquals("Pluxee", Banks.name("PLUXEE"))
        assertEquals("Amex", Banks.name("AD-AMEXIN"))
        assertEquals("JKBANK", Banks.name("JD-JKBANK"))
        assertEquals("HDFC", Banks.name("ADHDFCBK"))
        assertEquals("Zeta", Banks.name("AD-ZETAAP"))
        assertTrue(Banks.isMealCard("Zeta"))
        assertFalse(Banks.isMealCard("HDFC"))
    }

    // ---- card parser extras (not in the shared corpus) ----

    @Test fun statementWithLinkParsesMandateAndPromoDont() {
        val st = CardAlerts.parse("AD-HDFCBK", "HDFC Bank Credit Card XX5678 Statement: Total Due Rs.2,000.00, Min Due Rs.100.00, Due Date 05/01/2027. Pay now: https://hdfc.bank/pay", 1L)!!
        assertEquals(CardEventType.STATEMENT, st.type)
        assertEquals(LocalDate.of(2027, 1, 5), st.dueDate)
        val noMin = CardAlerts.parse("AD-AXISBK", "Axis Bank Credit Card XX5566 statement: Total amount due INR 3,000.00. Payment due date 08-01-2027.", 1L)!!
        assertNull(noMin.minDuePaise)
        assertNull(CardAlerts.parse("VM-HDFCBK", "Rs.649 for NETFLIX is due on 30-12-26 on your Credit Card XX5678 via e-mandate.", 1L))
        assertNull(CardAlerts.parse("VM-HDFCBK", "Your OTP for Credit Card XX5678 is 123456. Avl Lmt Rs.5,000", 1L))
        assertNull(CardAlerts.parse("VM-HDFCBK", "Pre-approved! Credit Card XX5678 limit has been increased to Rs.5,00,000. Apply now", 1L))
    }

    // ---- balances ----

    private fun obs(sender: String, last4: String?, bal: Long?, at: Long, source: Source = Source.SMS) = BalanceObservation(source, sender, last4, bal, at)

    @Test fun newestBalanceWins() {
        val v = Balances.compute(listOf(
            obs("AD-HDFCBK", "1234", 50_000_00, daysAgo(5)),
            obs("AD-HDFCBK", "1234", 42_000_00, daysAgo(1)),
            obs("AD-HDFCBK", "1234", null, daysAgo(0)),          // newer but no balance
            obs("hdfc.csv", "1234", 10_00, daysAgo(3), Source.STATEMENT),
        ), now)
        assertEquals(1, v.accounts.size)
        assertEquals(42_000_00L, v.accounts[0].balancePaise)
        assertEquals("HDFC", v.accounts[0].bank)
        assertEquals(daysAgo(1), v.accounts[0].asOf)
    }

    @Test fun staleHiddenNullLast4SkippedMealCardsApart() {
        val v = Balances.compute(listOf(
            obs("AD-HDFCBK", "1234", 42_000_00, daysAgo(2)),
            obs("VM-SBIINB", "9876", 8_000_00, daysAgo(61)),
            obs("VM-AXISBK", null, 5_000_00, daysAgo(1)),
            obs("VM-PLUXEE", "7777", 2_200_00, daysAgo(4)),
        ), now)
        assertEquals(listOf("1234"), v.accounts.map { it.last4 })
        assertEquals(listOf("7777"), v.mealCards.map { it.last4 })
        assertEquals(1, v.staleCount)
        assertEquals(42_000_00L, v.bankTotalPaise)
        assertEquals("3 days ago", Balances.age(daysAgo(3), now, zone))
        assertEquals("today", Balances.age(now, now, zone))
    }

    @Test fun netWorthSubtractsCardDuesAndSkipsCards() {
        val v = Balances.compute(listOf(
            obs("AD-HDFCBK", "1234", 42_000_00, daysAgo(2)),
            obs("AD-SBIINB", "9876", 8_000_00, daysAgo(2)),
            obs("BZ-HDFCBK", "5678", 48_000_00, daysAgo(1)),     // "Bal" on a credit-card alert
        ), now, creditCards = setOf("5678"), cardDuesPaise = 12_000_00)
        assertEquals(2, v.accounts.size)
        assertEquals(38_000_00L, v.netWorthPaise)
        assertNull(Balances.compute(emptyList(), now).netWorthPaise)
    }

    // ---- cards ----

    private fun statement(last4: String, total: Long, due: LocalDate?, at: Long, issuer: String = "HDFC") =
        CardEvent(CardEventType.STATEMENT, last4, issuer, total, total / 20, due, at)

    @Test fun cardPaidPartlyDueOverdue() {
        val events = listOf(statement("5678", 18_000_00, today.plusDays(10), daysAgo(10)))
        val none = Cards.summary("5678", events, emptyList(), now, today)
        assertEquals(CardPayState.DUE, none.state)
        assertEquals(10L, none.daysLeft)
        assertEquals(18_000_00L, none.remainingPaise)

        val part = Cards.summary("5678", events, listOf(txn(5_000_00, Direction.CREDIT, daysAgo(3), Kind.BILL_PAYMENT, "5678")), now, today)
        assertEquals(CardPayState.PARTLY_PAID, part.state)
        assertEquals(13_000_00L, part.remainingPaise)

        val paid = Cards.summary("5678", events, listOf(txn(18_000_00, Direction.CREDIT, daysAgo(3), Kind.BILL_PAYMENT, "5678")), now, today)
        assertEquals(CardPayState.PAID, paid.state)
        assertEquals(0L, paid.remainingPaise)

        // A payment before the statement doesn't count.
        val early = Cards.summary("5678", events, listOf(txn(18_000_00, Direction.CREDIT, daysAgo(12), Kind.BILL_PAYMENT, "5678")), now, today)
        assertEquals(CardPayState.DUE, early.state)

        val late = Cards.summary("5678", listOf(statement("5678", 1_000_00, today.minusDays(2), daysAgo(20))), emptyList(), now, today)
        assertEquals(CardPayState.OVERDUE, late.state)

        val nil = Cards.summary("5678", listOf(statement("5678", 0, null, daysAgo(2))), emptyList(), now, today)
        assertEquals(CardPayState.PAID, nil.state)        // a ₹0 statement counts as paid
    }

    @Test fun credDebitPaysWhenCardSmsMissing_noDoubleCount() {
        val events = listOf(statement("5678", 15_000_00, today.plusDays(5), daysAgo(10)))
        val cred = txn(15_000_00, Direction.DEBIT, daysAgo(2), Kind.BILL_PAYMENT, "1234", cp = "CRED Club")
        assertEquals(CardPayState.PAID, Cards.summary("5678", events, listOf(cred), now, today).state)
        // Bank debit and the card's own credit for the same payment: counted once.
        val both = listOf(txn(7_500_00, Direction.DEBIT, daysAgo(2), Kind.BILL_PAYMENT, "1234", cp = "HDFC CC BILL"),
            txn(7_500_00, Direction.CREDIT, daysAgo(2), Kind.BILL_PAYMENT, "5678"))
        val s = Cards.summary("5678", events, both, now, today)
        assertEquals(CardPayState.PARTLY_PAID, s.state)
        assertEquals(7_500_00L, s.paidPaise)
    }

    private val twoCards = listOf(statement("5678", 18_000_00, today.plusDays(5), daysAgo(10)), statement("4002", 23_000_00, today.plusDays(7), daysAgo(9), "ICICI"))
    private fun cred(amount: Long, days: Int = 2, cp: String = "CRED") = txn(amount, Direction.DEBIT, daysAgo(days), Kind.BILL_PAYMENT, "1234", cp = cp)
    private fun states(events: List<CardEvent>, vararg t: TxnView) = Cards.summaries(events, t.toList(), now).associate { it.last4 to it.state }

    @Test fun oneCredPaymentPaysOnlyTheCardWithThatBill() {
        assertEquals(mapOf("5678" to CardPayState.DUE, "4002" to CardPayState.PAID), states(twoCards, cred(23_000_00)))
        assertEquals(mapOf("5678" to CardPayState.PAID, "4002" to CardPayState.DUE), states(twoCards, cred(18_000_00)))
        assertEquals(mapOf("5678" to CardPayState.PAID, "4002" to CardPayState.PAID), states(twoCards, cred(18_000_00), cred(23_000_00)))
    }

    @Test fun credPaymentThatFitsNoOneCardPaysNone() {
        assertEquals(setOf(CardPayState.DUE), states(twoCards, cred(5_000_00)).values.toSet())
        // Two bills of the same amount: no telling which.
        val same = listOf(twoCards[0], statement("4002", 18_000_00, today.plusDays(7), daysAgo(9), "ICICI"))
        assertEquals(setOf(CardPayState.DUE), states(same, cred(18_000_00)).values.toSet())
    }

    @Test fun twoCardsOfOneBankAndACardNamedByNumber() {
        val hdfc = listOf(twoCards[0], statement("4002", 23_000_00, today.plusDays(7), daysAgo(9)))
        assertEquals(mapOf("5678" to CardPayState.DUE, "4002" to CardPayState.PAID), states(hdfc, cred(23_000_00, cp = "HDFC CC BILL")))
        assertEquals(mapOf("5678" to CardPayState.PARTLY_PAID, "4002" to CardPayState.DUE), states(hdfc, cred(5_000_00, cp = "HDFC CC 5678")))
    }

    @Test fun paymentTheOtherCardConfirmedIsNotCountedAgain() {
        // HDFC's own SMS confirmed ₹18,000; the unlinked CRED debit for it must not part-pay ICICI.
        val s = states(twoCards, cred(18_000_00), txn(18_000_00, Direction.CREDIT, daysAgo(2), Kind.BILL_PAYMENT, "5678"))
        assertEquals(mapOf("5678" to CardPayState.PAID, "4002" to CardPayState.DUE), s)
        // Its next statement has arrived since: still that card's old bill.
        val next = twoCards + statement("5678", 9_000_00, today.plusDays(25), daysAgo(1))
        assertEquals(mapOf("5678" to CardPayState.DUE, "4002" to CardPayState.DUE), states(next, cred(18_000_00)))
    }

    @Test fun reminderRepeatOfStatementDoesNotResetPaid() {
        val due = today.plusDays(4)
        val events = listOf(statement("4455", 4_500_00, due, daysAgo(15), "Kotak"), statement("4455", 4_500_00, due, daysAgo(1), "Kotak"))
        val paid = txn(4_500_00, Direction.CREDIT, daysAgo(5), Kind.BILL_PAYMENT, "4455")
        assertEquals(CardPayState.PAID, Cards.summary("4455", events, listOf(paid), now, today).state)
    }

    @Test fun cycleSpendSinceStatementOrLast30Days() {
        val events = listOf(statement("4002", 1_000_00, today.plusDays(10), daysAgo(8), "ICICI"))
        val txns = listOf(
            txn(1_000_00, Direction.DEBIT, daysAgo(10), last4 = "4002"),        // before the statement
            txn(2_000_00, Direction.DEBIT, daysAgo(5), last4 = "4002"),
            txn(500_00, Direction.DEBIT, daysAgo(4), last4 = "4002"),
            txn(300_00, Direction.DEBIT, daysAgo(3), last4 = "9999"),           // another card
            txn(200_00, Direction.CREDIT, daysAgo(2), Kind.REFUND, "4002"),
            txn(100_00, Direction.DEBIT, daysAgo(1), Kind.FAILED, "4002"),
        )
        assertEquals(2_500_00L, Cards.summary("4002", events, txns, now, today).cycleSpendPaise)
        val noStatement = Cards.summary("4002", listOf(CardEvent(CardEventType.LIMIT, "4002", "ICICI", 50_000_00, timestamp = daysAgo(1))), txns, now, today)
        assertEquals(CardPayState.NO_STATEMENT, noStatement.state)
        assertEquals(3_500_00L, noStatement.cycleSpendPaise)
    }

    @Test fun utilisationNeedsBothLimits() {
        assertEquals(0.25, Cards.utilisation(100_000_00, 75_000_00)!!, 1e-9)
        assertNull(Cards.utilisation(null, 75_000_00))
        assertNull(Cards.utilisation(100_000_00, null))
        val events = listOf(
            CardEvent(CardEventType.CREDIT_LIMIT, "5678", "HDFC", 300_000_00, timestamp = daysAgo(30)),
            CardEvent(CardEventType.LIMIT, "5678", "HDFC", 200_000_00, timestamp = daysAgo(9)),
            CardEvent(CardEventType.LIMIT, "5678", "HDFC", 240_000_00, timestamp = daysAgo(2)),
        )
        assertEquals(0.2, Cards.summary("5678", events, emptyList(), now, today).utilisation!!, 1e-9)
    }

    // ---- upcoming ----

    private fun monthly(merchant: String, amounts: List<Long>, lastDaysAgo: Int): List<TxnView> =
        amounts.reversed().mapIndexed { i, a -> txn(a, Direction.DEBIT, daysAgo(lastDaysAgo + i * 30), cp = merchant, cat = Category.ENTERTAINMENT) }

    @Test fun windowGroupingAndOverdue() {
        val txns = monthly("Netflix", List(4) { 649_00 }, 28) +       // next in 2 days
            monthly("Airtel", List(4) { 1_499_00 }, 15) +               // next in 15 days
            monthly("Gym", List(4) { 2_000_00 }, 35) +                  // 5 days overdue
            monthly("Old Sub", List(4) { 300_00 }, 45)                   // 15 days overdue: dropped
        val rec = Insights(zone).recurring(txns)
        val items = Upcoming.build(rec, txns, emptyList(), today, zone)
        assertEquals(listOf("Gym", "Netflix", "Airtel"), items.map { it.title })
        assertTrue(items[0].overdue)
        assertEquals(UpcomingGroup.THIS_WEEK, items[1].group)
        assertEquals(today.plusDays(2), items[1].date)
        assertEquals(UpcomingGroup.NEXT_MONTH, items[2].group)          // 9 Jan
        assertEquals(UpcomingGroup.LATER_THIS_MONTH, Upcoming.group(LocalDate.of(2026, 12, 31), LocalDate.of(2026, 12, 10)))
        assertFalse(Upcoming.inWindow(today.plusDays(36), today))
        assertTrue(Upcoming.inWindow(today.plusDays(35), today))
        assertEquals("2 bills due this week · ₹2,649", Upcoming.headline(items))
        assertEquals("1 bill in the next 35 days · ₹1,499", Upcoming.headline(items.filter { it.title == "Airtel" }))
    }

    @Test fun priceRiseAboveTenPercentIsFound() {
        val txns = monthly("Netflix", listOf(499_00, 499_00, 499_00, 649_00), 20)
        val rec = Insights(zone).recurring(txns)
        assertEquals(1, rec.size)
        val item = Upcoming.build(rec, txns, emptyList(), today, zone).single()
        assertEquals(649_00L, item.amountPaise)
        assertEquals(today.plusDays(10), item.date)                      // from the newest payment
        assertEquals(PriceChange(499_00, 649_00), item.priceChange)
        assertEquals("Price went up ₹499 → ₹649", item.priceChange!!.label)
    }

    @Test fun smallPriceChanges() {
        val txns = monthly("Spotify", listOf(119_00, 119_00, 119_00, 129_00), 20)   // +8.4%, ₹10
        val item = Upcoming.build(Insights(zone).recurring(txns), txns, emptyList(), today, zone).single()
        assertEquals(PriceChange(119_00, 129_00), item.priceChange)
        assertNull(Upcoming.priceChange(1_000_00, 1_040_00))     // 4%
        assertNull(Upcoming.priceChange(100_00, 109_00))         // 9% but only ₹9
        assertEquals(false, Upcoming.priceChange(649_00, 499_00)!!.up)
    }

    @Test fun cardDuesMergedAndRemindersPicked() {
        val cards = listOf(
            Cards.summary("4002", listOf(statement("4002", 23_456_00, today.plusDays(2), daysAgo(18), "ICICI")), emptyList(), now, today),
            Cards.summary("5678", listOf(statement("5678", 18_000_00, today.plusDays(1), daysAgo(18))),
                listOf(txn(18_000_00, Direction.CREDIT, daysAgo(2), Kind.BILL_PAYMENT, "5678")), now, today),
        )
        val txns = monthly("Netflix", List(4) { 649_00 }, 29) + monthly("Chai Club", List(4) { 50_00 }, 29)
        val items = Upcoming.build(Insights(zone).recurring(txns), txns, cards, today, zone)
        assertEquals(listOf("Netflix", "Chai Club", "ICICI card bill"), items.map { it.title })   // paid HDFC card left out
        val r = BillReminders.due(cards, items, today)
        assertEquals(listOf("card|4002|${today.plusDays(2)}|3", "bill|netflix|${today.plusDays(1)}"), r.map { it.key })
        assertEquals("ICICI ••4002 bill due in 2 days", r[0].title)
        // A day later the 1-day stage fires.
        assertEquals("card|4002|${today.plusDays(2)}|1", BillReminders.due(cards, emptyList(), today.plusDays(1)).single().key)
    }
}
