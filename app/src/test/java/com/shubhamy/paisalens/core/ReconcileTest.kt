package com.shubhamy.paisalens.core

import com.shubhamy.paisalens.core.Reconcile.Rec
import com.shubhamy.paisalens.core.Reconcile.Txn
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class ReconcileTest {
    private val zone = ZoneId.of("Asia/Kolkata")
    private val nov1 = LocalDate.of(2026, 11, 1)
    private val period = Reconcile.Period(nov1.toEpochDay(), LocalDate.of(2026, 11, 30).toEpochDay())
    private val scope = Reconcile.Scope("acct:1234", "1234", "HDFC ••1234", setOf("1234"))
    private fun at(day: Int, hour: Int = 12, min: Int = 0) = nov1.plusDays(day - 1L).atTime(hour, min).atZone(zone).toInstant().toEpochMilli()

    private val txns = mutableListOf<Txn>()
    private val recs = mutableListOf<Rec>()

    /** A transaction with one record per source given. */
    private fun add(id: Long, amount: Long, dir: Direction, ts: Long, vararg sources: Source, acct: String = "1234", balance: Long? = null,
                    kind: Kind = Kind.PAYMENT, stmtAmount: Long = amount, stmtTs: Long = ts, file: String = "nov.csv", raw: String = "row $id") {
        txns += Txn(id, amount, dir, kind, ts, acct)
        for (s in sources) recs += Rec(id, s, if (s == Source.STATEMENT) file else "AD-HDFCBK", if (s == Source.STATEMENT) stmtTs else ts,
            if (s == Source.STATEMENT) stmtAmount else amount, dir, acct, if (s == Source.STATEMENT) null else balance, if (s == Source.STATEMENT) raw else "sms $id")
    }

    private fun meta(opening: Long?, closing: Long?, skipped: List<String> = emptyList(), file: String = "nov.csv") =
        Reconcile.StatementMeta(1, "acct:1234", file, period.fromDay, period.toDay, opening, closing, 3, skipped.size, skipped, 0)

    private fun report(meta: Reconcile.StatementMeta? = null, kept: Set<Long> = emptySet(), s: Reconcile.Scope = scope, reviews: List<Reconcile.Review> = emptyList()) =
        Reconcile.report(s, period, txns, recs, reviews, meta, kept, zone)

    @Test fun statementBalanceCheckExact() {
        add(1, 5_000_00, Direction.CREDIT, at(3), Source.STATEMENT, Source.SMS)
        add(2, 2_000_00, Direction.DEBIT, at(10), Source.STATEMENT)
        add(3, 499_00, Direction.DEBIT, at(20), Source.STATEMENT)
        val r = report(meta(10_000_00, 12_501_00))
        val b = r.balance as Reconcile.BalanceCheck.FromStatement
        assertEquals(5_000_00, b.creditsPaise)
        assertEquals(2_499_00, b.debitsPaise)
        assertEquals(0, b.differencePaise)
        assertTrue(r.clean)
        assertEquals(period.toDay, r.throughDay)
        assertEquals(12_501_00L, r.closingPaise)
        // Section 2: rows only the statement had.
        assertEquals(listOf(2L, 3L), r.newFromStatement)
    }

    @Test fun statementBalanceCheckWithASkippedRow() {
        add(1, 5_000_00, Direction.CREDIT, at(3), Source.STATEMENT)
        add(2, 2_000_00, Direction.DEBIT, at(10), Source.STATEMENT)
        val line = "15/11/2026,ATM CASH ??? 1234,500.00,,"
        val r = report(meta(10_000_00, 12_500_00, listOf(line)))
        val b = r.balance as Reconcile.BalanceCheck.FromStatement
        assertEquals(-500_00, b.differencePaise)
        assertFalse(r.clean)
        val row = b.skipped.single()
        assertEquals(line, row.text)
        assertFalse(row.handled)
        assertEquals(500_00L, row.amountGuess)
        assertEquals(LocalDate.of(2026, 11, 15).toEpochDay(), row.dayGuess)
        // Added by hand as that statement's row: handled, and the totals close.
        add(3, 500_00, Direction.DEBIT, at(15), Source.STATEMENT, raw = line)
        val r2 = report(meta(10_000_00, 12_500_00, listOf(line)))
        assertTrue((r2.balance as Reconcile.BalanceCheck.FromStatement).skipped.single().handled)
        assertEquals(0, r2.balance!!.differencePaise)
        assertTrue(r2.clean)
    }

    @Test fun statementWithoutBalancesSaysSo() {
        add(1, 5_000_00, Direction.CREDIT, at(3), Source.STATEMENT)
        val r = report(meta(null, null))
        assertNull(r.balance)
        assertNotNull(r.balanceNote)
    }

    @Test fun smsBalanceChainGapIsLocated() {
        add(1, 1_000_00, Direction.DEBIT, at(2, 10), Source.SMS, balance = 99_000_00)
        add(2, 500_00, Direction.DEBIT, at(4, 10), Source.SMS)
        add(3, 2_000_00, Direction.DEBIT, at(6, 10), Source.SMS, balance = 96_500_00)
        // 1,200 left the account between day 6 and day 9 with no alert.
        add(4, 300_00, Direction.DEBIT, at(9, 10), Source.SMS, balance = 95_000_00)
        add(5, 5_000_00, Direction.CREDIT, at(12, 10), Source.SMS, balance = 1_00_000_00)
        val r = report()
        val b = r.balance as Reconcile.BalanceCheck.FromApp
        val gap = b.gap!!
        assertEquals(at(6, 10), gap.fromAt)
        assertEquals(at(9, 10), gap.toAt)
        assertEquals(-1_200_00, gap.differencePaise)
        assertEquals(-1_200_00, b.differencePaise)
        assertTrue(4L in gap.txnIds && 3L in gap.txnIds)
        assertFalse(r.clean)
        assertEquals(1_00_000_00L, r.closingPaise)

        // "Accept difference": an adjustment inside the gap closes the chain.
        txns += Txn(99, 1_200_00, Direction.DEBIT, Kind.PAYMENT, gap.atTimestamp, "1234", excluded = true)
        recs += Rec(99, Source.MANUAL, Reconcile.ADJUSTMENT_SENDER, gap.atTimestamp, 1_200_00, Direction.DEBIT, "1234", null, Reconcile.ADJUSTMENT_NOTE)
        val r2 = report()
        assertNull((r2.balance as Reconcile.BalanceCheck.FromApp).gap)
        assertEquals(0, r2.balance!!.differencePaise)
        assertTrue(r2.clean)
    }

    @Test fun failedPaymentsMoveNoMoneyButExcludedOnesDo() {
        add(1, 1_000_00, Direction.DEBIT, at(2, 10), Source.SMS, balance = 99_000_00)
        add(2, 700_00, Direction.DEBIT, at(3, 10), Source.SMS, kind = Kind.FAILED)
        add(3, 500_00, Direction.DEBIT, at(4, 10), Source.SMS, balance = 98_500_00)
        assertNull((report().balance as Reconcile.BalanceCheck.FromApp).gap)
        // Excluded from spending (e.g. lent money) still left the account.
        txns.replaceAll { if (it.id == 3L) it.copy(excluded = true) else it }
        assertNull((report().balance as Reconcile.BalanceCheck.FromApp).gap)
    }

    @Test fun sameDayOrderDriftIsNotAGap() {
        add(1, 1_000_00, Direction.DEBIT, at(2, 10), Source.SMS, balance = 99_000_00)
        // The bank's balance quote lags its own debit by a few minutes: two opposite gaps the same day.
        add(2, 200_00, Direction.DEBIT, at(5, 9, 0), Source.SMS, balance = 99_000_00)
        add(3, 300_00, Direction.DEBIT, at(5, 9, 5), Source.SMS, balance = 98_500_00)
        val b = report().balance as Reconcile.BalanceCheck.FromApp
        assertNull(b.gap)
        assertEquals(0, b.differencePaise)
    }

    @Test fun lessThanTwoBalancesMeansNoCheck() {
        add(1, 1_000_00, Direction.DEBIT, at(2, 10), Source.SMS, balance = 99_000_00)
        val r = report()
        assertNull(r.balance)
        assertNotNull(r.balanceNote)
    }

    @Test fun linkedCardIsCounted() {
        val book = AccountBook.build(listOf(
            AccountSetting("acct:1234", "1234", "HDFC", AccountType.SAVINGS, null),
            AccountSetting("acct:9999", "9999", "HDFC", AccountType.DEBIT_CARD, null, linkedTo = "acct:1234"),
        ), emptyList(), emptyList())
        val linked = Reconcile.Scope.of(book.byKey("acct:1234")!!, book)
        assertEquals(setOf("1234", "9999"), linked.members)
        add(1, 1_000_00, Direction.DEBIT, at(2, 10), Source.SMS, balance = 99_000_00)
        add(2, 1_250_00, Direction.DEBIT, at(3, 10), Source.SMS, acct = "9999", balance = 97_750_00)
        add(3, 750_00, Direction.DEBIT, at(4, 10), Source.SMS, balance = 97_000_00)
        assertNull((report(s = linked).balance as Reconcile.BalanceCheck.FromApp).gap)
        // Without the card the account looks like it lost money.
        val alone = report().balance as Reconcile.BalanceCheck.FromApp
        assertEquals(-1_250_00, alone.gap!!.differencePaise)
    }

    @Test fun notOnStatementListsADuplicateAndAWrongAccountTxn() {
        add(1, 649_00, Direction.DEBIT, at(5, 9), Source.SMS, Source.STATEMENT)
        add(2, 2_000_00, Direction.DEBIT, at(10), Source.STATEMENT)
        // The same Netflix payment again (an SMS and its notification that didn't merge).
        add(3, 649_00, Direction.DEBIT, at(5, 9, 20), Source.NOTIFICATION)
        // An SMS read as this account that was really another one.
        add(4, 4_500_00, Direction.DEBIT, at(12, 18), Source.SMS)
        // Failed payments and adjustments aren't asked about; nor is a day the statement doesn't cover.
        add(5, 100_00, Direction.DEBIT, at(13, 18), Source.SMS, kind = Kind.FAILED)
        txns += Txn(6, 50_00, Direction.DEBIT, Kind.PAYMENT, at(14), "1234", excluded = true)
        recs += Rec(6, Source.MANUAL, Reconcile.ADJUSTMENT_SENDER, at(14), 50_00, Direction.DEBIT, "1234", null, Reconcile.ADJUSTMENT_NOTE)
        val m = meta(10_000_00, null).copy(toDay = LocalDate.of(2026, 11, 25).toEpochDay())
        add(7, 99_00, Direction.DEBIT, at(28), Source.SMS)
        val r = report(m)
        assertEquals(listOf(3L, 4L), r.notOnStatement)
        assertFalse(r.clean)
        // "Keep" moves it aside; kept items don't block the result.
        val k = report(m.copy(closingPaise = null), kept = setOf(3L, 4L))
        assertEquals(emptyList<Long>(), k.notOnStatement)
        assertEquals(listOf(3L, 4L), k.keptNotOnStatement)
        assertTrue(k.clean)
        // Without a statement there's nothing to compare against.
        assertTrue(report().notOnStatement.isEmpty())
    }

    @Test fun mismatchedAmountOrDateIsReported() {
        add(1, 1_100_00, Direction.DEBIT, at(5, 9), Source.SMS, Source.STATEMENT, stmtAmount = 1_000_00)
        add(2, 300_00, Direction.DEBIT, at(8, 22), Source.SMS, Source.STATEMENT, stmtTs = at(11))
        // A day apart (late-night payment posted next day) is normal.
        add(3, 400_00, Direction.DEBIT, at(9, 23, 50), Source.SMS, Source.STATEMENT, stmtTs = at(10))
        val r = report()
        assertEquals(listOf(1L, 2L), r.mismatches.map { it.txnId })
        assertEquals(Reconcile.MismatchKind.AMOUNT, r.mismatches[0].kind)
        assertEquals(1_000_00L, r.mismatches[0].statementPaise)
        assertEquals(1_100_00L, r.mismatches[0].otherPaise)
        assertEquals(Reconcile.MismatchKind.DATE, r.mismatches[1].kind)
        assertEquals(3L, r.mismatches[1].dayDiff)
    }

    @Test fun openReviewsOnTheAccountAreListed() {
        add(1, 649_00, Direction.DEBIT, at(5, 9), Source.SMS)
        add(2, 649_00, Direction.DEBIT, at(5, 12), Source.STATEMENT)
        add(3, 99_00, Direction.DEBIT, at(5, 12), Source.SMS, acct = "5555")
        val reviews = listOf(Reconcile.Review(1, 2, 1), Reconcile.Review(2, 3, 30))
        val r = report(reviews = reviews)
        assertEquals(listOf(1L), r.duplicates.map { it.id })
        assertFalse(r.clean)
    }

    @Test fun creditCardHasNoBalanceCheck() {
        add(1, 1_000_00, Direction.DEBIT, at(2, 10), Source.SMS, balance = 99_000_00)
        add(2, 1_000_00, Direction.DEBIT, at(3, 10), Source.SMS, balance = 50_000_00)
        val r = report(s = scope.copy(type = AccountType.CREDIT_CARD))
        assertNull(r.balance)
        assertTrue(r.balanceNote!!.contains("limits"))
    }

    @Test fun lastFullMonth() {
        val p = Reconcile.Period.lastFullMonth(LocalDate.of(2026, 12, 25))
        assertEquals(LocalDate.of(2026, 11, 1).toEpochDay(), p.fromDay)
        assertEquals(LocalDate.of(2026, 11, 30).toEpochDay(), p.toDay)
    }

    @Test fun guessRowReadsPdfAndCsvLines() {
        assertEquals(1_250_50L to LocalDate.of(2026, 11, 3).toEpochDay(), Reconcile.guessRow("2026-11-3 POS ??? 1,250.50 45,000.00"))
        assertEquals(99_00L to LocalDate.of(2026, 11, 4).toEpochDay(), Reconcile.guessRow("04/11/2026,UPI-XYZ,99.00,,"))
        assertEquals(null to null, Reconcile.guessRow("*** end of statement ***"))
    }
}
