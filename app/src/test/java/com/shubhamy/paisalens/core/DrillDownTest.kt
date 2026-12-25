package com.shubhamy.paisalens.core

import org.junit.Assert.*
import org.junit.Test
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.YearMonth
import java.time.ZoneId

/**
 * Every drill-down's total must equal the number the user tapped. The fixture is built to
 * catch differing inclusion rules: excluded, failed, transfers, refunds (one month where they
 * exceed spending), a statement row without time, two display names sharing a merchant key,
 * payments at 03:59 / 04:00 / 22:00 and rows on the month boundary.
 */
class DrillDownTest {
    private val zone = ZoneId.of("Asia/Kolkata")
    private val dec = YearMonth.of(2026, 12)
    private val ins = Insights(zone)
    private var id = 0L

    private fun ts(y: Int, mo: Int, d: Int, h: Int, mi: Int = 0, s: Int = 0) = LocalDateTime.of(y, mo, d, h, mi, s).atZone(zone).toInstant().toEpochMilli()
    private fun t(at: Long, paise: Long, cat: Category, merchant: String, dir: Direction = Direction.DEBIT, kind: Kind = Kind.PAYMENT,
                  excluded: Boolean = false, timeKnown: Boolean = true, acct: String? = "1234", ch: Channel = Channel.UPI) =
        TxnView(++id, paise, dir, kind, cat, merchant, at, ch, timeKnown, excluded, acct)

    private val data: List<TxnView> = buildList {
        for (i in 0 until 6) {
            val m = dec.minusMonths(5L - i)
            add(t(ts(m.year, m.monthValue, 1, 10), 80_000_00, Category.INCOME, "ACME", Direction.CREDIT))
            add(t(ts(m.year, m.monthValue, 2, 9), 20_000_00, Category.RENT, "Landlord", acct = "9876"))
            add(t(ts(m.year, m.monthValue, 25, 7), 499_00, Category.ENTERTAINMENT, "Netflix"))
            for (d in 3..14) add(t(ts(m.year, m.monthValue, d, 17), 20_00, Category.FOOD, "Chai Point"))
            add(t(ts(m.year, m.monthValue, 6, 21), (1_000_00 + i * 700_00).toLong(), Category.SHOPPING, "Amazon", ch = Channel.CARD, acct = "5678"))
        }
        // December extras.
        add(t(ts(2026, 12, 1, 0, 0, 0), 300_00, Category.FOOD, "Swiggy"))                          // first instant of the month
        add(t(ts(2026, 11, 30, 23, 59, 59), 777_00, Category.FOOD, "Swiggy"))                       // last instant of November
        add(t(ts(2026, 12, 5, 3, 59), 450_00, Category.FOOD, "SWIGGY LTD"))                          // same key, other display name
        add(t(ts(2026, 12, 5, 4, 0), 650_00, Category.FOOD, "Swiggy"))
        add(t(ts(2026, 12, 12, 22, 0), 3_200_00, Category.SHOPPING, "Myntra", ch = Channel.CARD, acct = "5678"))
        add(t(ts(2026, 12, 13, 23, 30), 2_900_00, Category.FOOD, "Zomato"))                          // a Sunday night
        add(t(ts(2026, 12, 9, 12, 0), 5_000_00, Category.TRAVEL, "Indigo", timeKnown = false))       // statement row
        add(t(ts(2026, 12, 10, 12, 0), 9_999_00, Category.SHOPPING, "Excluded Shop", excluded = true))
        add(t(ts(2026, 12, 11, 12, 0), 8_888_00, Category.FOOD, "Failed Cafe", kind = Kind.FAILED))
        add(t(ts(2026, 12, 14, 9, 0), 10_000_00, Category.TRANSFER, "Me", acct = "1234"))
        add(t(ts(2026, 12, 15, 12, 0), 1_200_00, Category.REFUND, "Amazon", Direction.CREDIT, Kind.REFUND, acct = "5678"))
        add(t(ts(2026, 12, 16, 11, 0), 18_000_00, Category.CARD_BILL, "HDFC Card", Direction.CREDIT, Kind.BILL_PAYMENT, acct = "5678"))
        // November: rows the savings figure must not count.
        add(t(ts(2026, 11, 18, 9, 0), 5_000_00, Category.TRANSFER, "Me Again"))
        add(t(ts(2026, 11, 19, 9, 0), 7_000_00, Category.CARD_BILL, "HDFC Card Pay", kind = Kind.BILL_PAYMENT))
        add(t(ts(2026, 11, 20, 9, 0), 3_000_00, Category.SHOPPING, "Excluded Too", excluded = true))
        // October: refunds bigger than spending in a fresh category merchant.
        add(t(ts(2026, 10, 20, 12, 0), 90_000_00, Category.REFUND, "Big Refund", Direction.CREDIT, Kind.REFUND))
    }

    private fun total(d: TxnFilter) = d.run(data, zone).totalPaise

    // ---- TxnFilter ----

    @Test fun filterFields() {
        val v = data
        fun n(f: TxnFilter) = f.apply(v, zone).size
        assertEquals(v.count { it.direction == Direction.CREDIT }, n(TxnFilter(direction = Direction.CREDIT)))
        assertEquals(1, n(TxnFilter(kinds = setOf(Kind.FAILED))))
        assertEquals(2, n(TxnFilter(kinds = setOf(Kind.REFUND))))
        assertEquals(6 + 1, n(TxnFilter(category = Category.SHOPPING, accountLast4 = "5678")))
        assertEquals(4, n(TxnFilter(merchantKey = Similarity.key("Swiggy"))))       // "SWIGGY LTD" shares the key
        assertEquals(v.count { it.accountLast4 == "9876" }, n(TxnFilter(accountLast4 = "9876")))
        assertEquals(listOf(1L, 2L), TxnFilter(ids = setOf(2L, 1L)).apply(v, zone).map { it.id }.sortedBy { it })
        // Newest first.
        val all = TxnFilter().apply(v, zone)
        assertEquals(all.sortedByDescending { it.timestamp }, all)
    }

    @Test fun basisAndEdgeRules() {
        val unknown = listOf(t(ts(2026, 12, 3, 10), 100_00, Category.FOOD, "Unknown"))
        assertTrue(TxnFilter(merchantKey = Similarity.key("Unknown")).apply(unknown, zone).isEmpty())
        // hourTo may be 24 (to the end of the day).
        assertTrue(TxnFilter(hourFrom = 22, hourTo = 24).apply(data, zone).any { it.merchant == "Zomato" })
        // Basis decides the rows: SPEND drops excluded, failed and transfers; ALL keeps them.
        val dec = TxnFilter.month(dec, zone)
        val allNames = dec.copy(basis = Basis.ALL).apply(data, zone).map { it.merchant }
        assertTrue(allNames.containsAll(listOf("Excluded Shop", "Failed Cafe", "Me")))
        assertTrue(dec.copy(basis = Basis.SPEND).apply(data, zone).none { it.merchant in setOf("Excluded Shop", "Failed Cafe", "Me", "ACME") })
        assertTrue(dec.copy(basis = Basis.COUNTED).apply(data, zone).none { it.merchant in setOf("Excluded Shop", "Failed Cafe") })
        val all = dec.copy(basis = Basis.ALL).run(data, zone)
        assertEquals(all.inPaise - all.outPaise, all.totalPaise)
        assertEquals(DrillTotal.NET, all.total.label)
        // COUNTED one way only: the plain sum.
        assertEquals(dec.copy(basis = Basis.COUNTED, direction = Direction.DEBIT).run(data, zone).outPaise,
            dec.copy(basis = Basis.COUNTED, direction = Direction.DEBIT).run(data, zone).totalPaise)
    }

    @Test fun monthBoundsAreInclusiveExclusive() {
        val f = TxnFilter.month(dec, zone)
        val swiggy = f.copy(merchantKey = "swiggy").apply(data, zone)
        assertTrue(swiggy.any { it.timestamp == ts(2026, 12, 1, 0) })
        assertFalse(swiggy.any { it.timestamp == ts(2026, 11, 30, 23, 59, 59) })
    }

    @Test fun hourRangeWrapsAndNeedsKnownTime() {
        assertTrue(TxnFilter.inHours(23, 22, 4)); assertTrue(TxnFilter.inHours(3, 22, 4)); assertFalse(TxnFilter.inHours(4, 22, 4))
        assertTrue(TxnFilter.inHours(22, 22, 4)); assertFalse(TxnFilter.inHours(21, 22, 4)); assertTrue(TxnFilter.inHours(5, 5, 12)); assertFalse(TxnFilter.inHours(12, 5, 12))
        val late = TxnFilter.month(dec, zone).copy(hourFrom = 22, hourTo = 4).apply(data, zone).map { it.merchant }.toSet()
        assertEquals(setOf("SWIGGY LTD", "Myntra", "Zomato", "Swiggy"), late)   // 00:00, 03:59, 22:00, 23:30; not 04:00
        assertEquals(0, TxnFilter(hourFrom = 12, hourTo = 13, merchantKey = "indigo").apply(data, zone).size)   // no time known
        assertEquals(1, TxnFilter(hourFrom = 4, hourTo = 5, merchantKey = "swiggy").apply(data, zone).size)
        assertEquals(2, TxnFilter(hourFrom = 4, merchantKey = "swiggy").apply(data, zone).size)                  // hourTo defaults to 24
    }

    @Test fun weekdayIsIsoAndIgnoresTime() {
        val sunday = TxnFilter.month(dec, zone).copy(weekday = 7).apply(data, zone)
        assertTrue(sunday.all { java.time.Instant.ofEpochMilli(it.timestamp).atZone(zone).dayOfWeek == DayOfWeek.SUNDAY })
        assertTrue(sunday.any { it.merchant == "Zomato" })
        val wed = TxnFilter.month(dec, zone).copy(weekday = 3).apply(data, zone)
        assertTrue(wed.any { it.merchant == "Indigo" })   // statement rows still have a day
    }

    @Test fun combinedFieldsAnd() {
        val f = TxnFilter.month(dec, zone).copy(category = Category.FOOD, merchantKey = "swiggy", hourFrom = 0, hourTo = 4)
        assertEquals(setOf(300_00L, 450_00L), f.apply(data, zone).map { it.amountPaise }.toSet())
    }

    // ---- Home: summary, trend, insights ----

    @Test fun monthSummaryNumbers() {
        val s = ins.summary(data, dec)
        assertEquals(s.netSpentPaise, total(s.spentDrill))
        assertEquals(s.incomePaise, total(s.incomeDrill))
        assertEquals(s.refundsPaise, total(s.refundsDrill))
        assertEquals(s.txnCount, s.countDrill.run(data, zone).countedCount)
        for ((c, v) in s.byCategory) assertEquals("category $c", v, total(s.categoryDrill(c)))
        for ((m, v) in s.topMerchants) assertEquals("merchant $m", v, total(s.merchantDrill(m)))
        for ((ch, v) in s.byChannel) assertEquals("channel $ch", v, total(s.channelDrill(ch)))
        // Excluded / failed / transfer rows are not listed for spending.
        val listed = s.spentDrill.run(data, zone).rows.map { it.merchant }
        assertFalse(listed.any { it in setOf("Excluded Shop", "Failed Cafe", "Me", "ACME", "HDFC Card") })
        assertTrue("refunds are part of net spending", listed.contains("Amazon") && s.spentDrill.run(data, zone).inPaise == 1_200_00L)
    }

    @Test fun trendAndRefundHeavyMonth() {
        for ((m, v) in ins.trend(data, dec, 6)) assertEquals("trend $m", v, total(TxnFilter.spent(m, zone)))
        // October: refunds exceed spending, so both are 0, not negative.
        assertEquals(0L, ins.summary(data, YearMonth.of(2026, 10)).netSpentPaise)
        assertEquals(0L, total(TxnFilter.spent(YearMonth.of(2026, 10), zone)))
    }

    @Test fun everyInsightHasMatchingDrill() {
        val s = ins.summary(data, dec)
        val notes = ins.insights(data, dec)
        assertTrue(notes.size >= 4)
        for (n in notes) assertTrue("${n.title} lists nothing", n.drill.run(data, zone).rows.isNotEmpty())
        val regular = notes.first { it.title.contains("regular payment") }
        assertEquals(ins.recurring(data).flatMap { it.ids }.toSet(), regular.drill.run(data, zone).rows.map { it.id }.toSet())
        val top = notes.first { it.title.startsWith("Top merchant") }
        assertEquals(s.topMerchants.first().second, total(top.drill))
        val late = notes.first { it.title.startsWith("Late-night") }
        val lateSum = ins.byHour(data.filter { ins.monthOf(it.timestamp) == dec }).filterKeys { it >= 22 || it < 4 }.values.sum()
        assertEquals(lateSum, total(late.drill))
        assertTrue(late.title.endsWith(Amounts.format(total(late.drill))))
        notes.firstOrNull { it.title.startsWith("Spending") }?.let { assertEquals(s.netSpentPaise, total(it.drill)) }
        notes.filter { it.title.contains("above usual") }.forEach { n -> assertEquals(s.byCategory.first { it.first.label == n.drill.title }.second, total(n.drill)) }
    }

    // ---- Insights "By month" ----

    @Test fun weekdayAndHourBars() {
        val inMonth = data.filter { ins.monthOf(it.timestamp) == dec }
        val wd = ins.byWeekday(inMonth)
        for (d in DayOfWeek.entries) assertEquals("weekday $d", wd[d] ?: 0L, total(ins.weekdayDrill(dec, d)))
        val buckets = ins.bucketTotals(ins.byHour(inMonth))
        for ((b, v) in buckets) assertEquals("bucket ${b.label}", v, total(ins.hourDrill(dec, b.fromHour, b.toHour)))
        assertEquals(4, buckets.size)
        // Night includes 04:00 (the old 0..4 bucket); late-night does not.
        assertTrue(ins.hourDrill(dec, 22, 5).run(data, zone).rows.any { it.amountPaise == 650_00L })
    }

    @Test fun recurringRows() {
        val subs = ins.recurring(data)
        val netflix = subs.first { it.merchant == "Netflix" }
        val r = TxnFilter.merchant(netflix.merchant).run(data, zone)
        assertEquals(netflix.occurrences, r.rows.size)
        assertEquals(netflix.typicalPaise * netflix.occurrences, r.totalPaise)
    }

    // ---- Patterns overview ----

    @Test fun patternsEveryFigure() {
        val o = Patterns(zone).overview(data, dec, 6, endIsPartial = true)
        val d = o.drills
        val full = o.monthsCovered - 1
        assertEquals(o.avgMonthlySpendPaise, total(d.spend) / full / 100 * 100)
        assertEquals(o.avgMonthlyIncomePaise, total(d.income) / full / 100 * 100)
        val inc = total(d.income); val kept = total(d.saved)
        assertEquals(o.savingsRatePct, (kept * 100 / inc).toInt())
        // Exactly income − net spending over the full months: transfers, card bills and excluded rows left out.
        val fullRows = data.filter { val m = ins.monthOf(it.timestamp); m >= o.from && m < dec }
        val net = (fullRows.filter { it.isSpend }.sumOf { it.amountPaise } - fullRows.filter { it.isRefund }.sumOf { it.amountPaise }).coerceAtLeast(0)
        assertEquals(fullRows.filter { it.isIncome }.sumOf { it.amountPaise } - net, kept)
        assertTrue(d.saved.run(data, zone).rows.none { it.merchant in setOf("Me Again", "HDFC Card Pay", "Excluded Too") })
        for ((m, v) in o.monthly) assertEquals("month $m", v, total(d.months.getValue(m)))
        for (c in o.categories) assertEquals("category ${c.category}", c.totalPaise, total(c.drill))
        for (m in o.merchants) {
            val r = m.drill.run(data, zone)
            assertEquals("merchant ${m.merchant}", m.totalPaise, r.totalPaise)
            assertEquals(m.count, r.countedCount)
        }
        assertEquals(o.smallTotalPaise, total(d.small))
        assertEquals(o.smallCount, d.small.run(data, zone).countedCount)
        val p = d.payments.run(data, zone)
        assertEquals(o.avgPaymentPaise, p.totalPaise / p.countedCount / 100 * 100)
        // Biggest day: its drill has the largest total of the seven.
        val dayTotals = (1..7).associateWith { total(d.topWeekday!!.copy(weekday = it)) }
        assertEquals(o.topWeekday!!.value, dayTotals.maxBy { it.value }.key)
        // Busiest hour by count.
        val hourCounts = (0..23).associateWith { h -> d.peakHour!!.copy(hourFrom = h, hourTo = (h + 1) % 24).run(data, zone).countedCount }
        assertEquals(o.peakHour, hourCounts.maxBy { it.value }.key)
        // Late night share of timed spending.
        val timed = (0..23).sumOf { h -> total(d.peakHour!!.copy(hourFrom = h, hourTo = (h + 1) % 24)) }
        assertEquals(o.lateNightPct, (total(d.lateNight!!) * 100 / timed).toInt())
        assertTrue(d.recurring!!.run(data, zone).rows.any { it.merchant == "Netflix" })
        assertTrue(d.weekend!!.run(data, zone).rows.isNotEmpty())
        for (h in o.highlights) assertTrue("${h.title} lists nothing", h.drill.run(data, zone).rows.isNotEmpty())
        o.highestMonth?.let { (m, v) -> assertEquals(v, total(d.months.getValue(m))) }
    }

    // ---- Money: balances, cards, upcoming ----

    @Test fun cardsBalancesUpcoming() {
        val now = ts(2026, 12, 20, 12)
        val today = LocalDate.of(2026, 12, 20)
        val events = listOf(CardEvent(CardEventType.STATEMENT, "5678", "HDFC", 18_000_00, 900_00, today.plusDays(6), ts(2026, 12, 8, 9)))
        val c = Cards.summary("5678", events, data, now, today)
        assertEquals(c.cycleSpendPaise, total(c.cycleDrill))
        assertEquals(3_200_00L, c.cycleSpendPaise)          // Myntra; not the refund or the bill payment
        assertEquals(c.paidPaise, total(c.paidDrill))
        assertEquals(CardPayState.PAID, c.state)

        val acct = AccountBalance("1234", "HDFC Bank", 1_00_000_00, now)
        val r = acct.drill.run(data, zone)
        assertTrue(r.rows.isNotEmpty())
        assertTrue(r.rows.all { it.accountLast4 == "1234" })
        assertTrue("FLOW lists uncounted rows too", r.rows.any { it.kind == Kind.FAILED })
        assertEquals(r.inPaise - r.outPaise, r.totalPaise)

        val upcoming = Upcoming.build(ins.recurring(data), data, listOf(c), today, zone)
        val netflix = upcoming.first { it.title == "Netflix" }
        assertTrue(netflix.drill!!.run(data, zone).rows.size >= 6)
    }

    @Test fun everyChipMatchesItsDrill() {
        val s = ins.summary(data, dec)
        val o = Patterns(zone).overview(data, dec, 6, endIsPartial = true)
        val drills = listOf(s.spentDrill, s.countDrill, TxnFilter.spent(YearMonth.of(2026, 11), zone), TxnFilter.account("5678", "card"),
            AccountBalance("1234", "HDFC", 0, 0).drill, o.drills.saved, o.drills.spend, s.categoryDrill(Category.FOOD))
        for (d in drills) {
            val r = d.run(data, zone)
            assertTrue("${d.title}: no chips", r.chips.isNotEmpty())
            for (c in r.chips) assertEquals("${d.title} › ${c.label}", c.paise, total(c.drill))
        }
        // Amazon on the hero: spend minus its refund.
        val amazon = s.spentDrill.run(data, zone).chips.firstOrNull { it.label == "Amazon" }
        if (amazon != null) assertEquals(1_000_00L + 5 * 700_00L - 1_200_00L, amazon.paise)
    }

    @Test fun chipsNarrow() {
        val s = ins.summary(data, dec)
        val r = s.categoryDrill(Category.FOOD).run(data, zone)
        assertTrue(r.chips.size in 2..5)
        val swiggy = r.chips.first { it.drill.merchantKey == "swiggy" }
        assertEquals(swiggy.paise, total(swiggy.drill))
        assertEquals(r.chips.sumOf { it.paise }, r.chips.sumOf { total(it.drill) })
    }
}
