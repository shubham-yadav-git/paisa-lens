package com.shubhamy.paisalens.core

import org.junit.Assert.*
import org.junit.Test
import java.time.DayOfWeek
import java.time.LocalDateTime
import java.time.YearMonth
import java.time.ZoneId

/** Six synthetic months with a known shape: salary, rent, daily chai, growing shopping, weekend food. */
class PatternsTest {
    private val zone = ZoneId.of("Asia/Kolkata")
    private val end = YearMonth.of(2026, 12)
    private var id = 0L

    private fun t(m: YearMonth, day: Int, hour: Int, paise: Long, cat: Category, merchant: String, dir: Direction = Direction.DEBIT) =
        TxnView(++id, paise, dir, Kind.PAYMENT, cat, merchant, LocalDateTime.of(m.year, m.month, day, hour, 0).atZone(zone).toInstant().toEpochMilli())

    private fun data(): List<TxnView> {
        val out = mutableListOf<TxnView>()
        for (i in 0 until 6) {
            val m = end.minusMonths(5L - i)
            out += t(m, 1, 10, 80_000_00, Category.INCOME, "ACME PVT LTD", Direction.CREDIT)
            out += t(m, 2, 9, 20_000_00, Category.RENT, "Landlord")
            for (d in 3..22) out += t(m, d, 17, 20_00, Category.FOOD, "Chai Point")                // 20 small payments
            out += t(m, 5, 20, (2_000_00 + i * 1_500_00).toLong(), Category.SHOPPING, "Amazon")     // shopping grows
            // Weekend dinners: first Saturday of the month at 21:00.
            val sat = (1..7).first { m.atDay(it).dayOfWeek == DayOfWeek.SATURDAY }
            out += t(m, sat, 21, 3_000_00, Category.FOOD, "Swiggy")
        }
        return out
    }

    @Test fun averagesSavingsAndMonths() {
        val o = Patterns(zone).overview(data(), end, 6, endIsPartial = false)
        assertEquals(6, o.monthsCovered)
        assertEquals(YearMonth.of(2026, 7), o.from)
        assertEquals(80_000_00L, o.avgMonthlyIncomePaise)
        // Per month: rent 20,000 + chai 400 + dinner 3,000 + shopping (2,000..9,500, avg 5,750) = 29,150.
        assertEquals(29_150_00L, o.avgMonthlySpendPaise)
        assertEquals(63, o.savingsRatePct)
        assertEquals(YearMonth.of(2026, 12), o.highestMonth!!.first)
        assertEquals(YearMonth.of(2026, 7), o.lowestMonth!!.first)
    }

    @Test fun categoriesMerchantsAndTrend() {
        val o = Patterns(zone).overview(data(), end, 6, endIsPartial = false)
        assertEquals(Category.RENT, o.categories.first().category)
        val shopping = o.categories.first { it.category == Category.SHOPPING }
        assertTrue("shopping should be rising: ${shopping.changePct}", shopping.changePct!! > 50)
        assertEquals(0, o.categories.first { it.category == Category.RENT }.changePct)
        assertEquals("Landlord", o.merchants.first().merchant)
        assertEquals(120, o.merchants.first { it.merchant == "Chai Point" }.count)
    }

    @Test fun habits() {
        val o = Patterns(zone).overview(data(), end, 6, endIsPartial = false)
        assertEquals(120, o.smallCount)
        assertEquals(400_00L, o.smallPerMonthPaise)
        assertEquals(17, o.peakHour)         // the daily 5 pm chai, not the one big rent transfer
        assertTrue(o.highlights.any { it.title.contains("Shopping rising") })
        assertTrue(o.highlights.any { it.title.startsWith("You keep 63%") })
    }

    @Test fun runningMonthIsLeftOutOfAverages() {
        // December has only salary + rent so far: it must not pull the averages down.
        val partial = data().filter { !(it.timestamp >= LocalDateTime.of(2026, 12, 3, 0, 0).atZone(zone).toInstant().toEpochMilli()) }
        val o = Patterns(zone).overview(partial, end, 6, endIsPartial = true)
        assertEquals(6, o.monthly.size)
        // Jul..Nov: rent 20,000 + chai 400 + dinner 3,000 + shopping avg (2,000..8,000 = 5,000) = 28,400.
        assertEquals(28_400_00L, o.avgMonthlySpendPaise)
        assertEquals(YearMonth.of(2026, 7), o.lowestMonth!!.first)
    }

    @Test fun shortWindowAndEmpty() {
        val three = Patterns(zone).overview(data(), end, 3, endIsPartial = false)
        assertEquals(3, three.monthsCovered)
        assertNull(three.categories.first().changePct)   // too short to compare
        val empty = Patterns(zone).overview(emptyList(), end, null)
        assertTrue(empty.isEmpty)
        assertTrue(empty.highlights.isEmpty())
        // "All" starts at the first transaction, not years earlier.
        assertEquals(6, Patterns(zone).overview(data(), end, null, endIsPartial = false).monthsCovered)
    }
}
