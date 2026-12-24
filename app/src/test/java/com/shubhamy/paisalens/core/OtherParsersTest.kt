package com.shubhamy.paisalens.core

import org.junit.Assert.*
import org.junit.Test
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZonedDateTime

class OtherParsersTest {
    private val zone = ZoneId.of("Asia/Kolkata")

    @Test fun notificationFormats() {
        val p = NotificationParser.parse("com.phonepe.app", "Payment Successful", "Paid ₹250 to Swiggy", 1L, "k1")!!
        assertEquals(25000L, p.amountPaise); assertEquals(Direction.DEBIT, p.direction); assertEquals("Swiggy", p.counterparty)
        val g = NotificationParser.parse("com.google.android.apps.nbu.paisa.user", "Rahul Kumar", "Rahul Kumar sent you ₹1,000", 1L, "k2")!!
        assertEquals(100000L, g.amountPaise); assertEquals(Direction.CREDIT, g.direction); assertEquals("Rahul Kumar", g.counterparty)
        val r = NotificationParser.parse("net.one97.paytm", null, "₹500 received from Priya Sharma in your bank account", 1L, "k3")!!
        assertEquals(Direction.CREDIT, r.direction); assertEquals("Priya Sharma", r.counterparty)
    }

    @Test fun notificationIgnoresOtherAppsAndNoise() {
        assertNull(NotificationParser.parse("com.whatsapp", "Rahul", "Paid ₹250 to Swiggy", 1L))
        assertNull(NotificationParser.parse("com.phonepe.app", "Offer", "Get cashback up to ₹100 on your next recharge", 1L))
        assertNull(NotificationParser.parse("com.phonepe.app", "Request", "Rahul requested ₹200 from you", 1L))
        assertNull(NotificationParser.parse("com.phonepe.app", "Payment failed", "Payment of ₹300 to Zomato failed", 1L))
    }

    @Test fun notificationRepostIsSameHash() {
        val a = NotificationParser.parse("com.phonepe.app", "Payment Successful", "Paid ₹250 to Swiggy", 1L, "key")!!
        val b = NotificationParser.parse("com.phonepe.app", "Payment Successful", "Paid ₹250 to Swiggy", 99_999L, "key")!!
        val c = NotificationParser.parse("com.phonepe.app", "Payment Successful", "Paid ₹250 to Swiggy", 99_999L, "other-key")!!
        assertEquals(a.rawHash, b.rawHash); assertNotEquals(a.rawHash, c.rawHash)
    }

    @Test fun bankCsvWithDebitCreditColumns() {
        val csv = """
            HDFC BANK Ltd. Statement of accounts
            Account No : XXXXXXXX1234
            Date,Narration,Chq./Ref.No.,Value Dt,Withdrawal Amt.,Deposit Amt.,Closing Balance
            24/12/26,UPI-SWIGGY-swiggy@icici-ICIC0000001-436512345678-Payment,0000436512345678,24/12/26,450.00,,"10,550.00"
            25/12/26,NEFT CR-ACME PVT LTD-SALARY,N123456789012,25/12/26,,"85,000.00","95,550.00"
            ,,,,,,
        """.trimIndent()
        val rep = StatementImporter.import("hdfc.csv", csv, "1234", zone)
        assertTrue(rep.headerFound)
        assertEquals(2, rep.records.size)
        val a = rep.records[0]
        assertEquals(45000L, a.amountPaise); assertEquals(Direction.DEBIT, a.direction)
        assertEquals("SWIGGY", a.counterparty); assertEquals(Channel.UPI, a.channel)
        assertEquals("436512345678", Matcher.normRef(a.ref!!))
        assertEquals(Direction.CREDIT, rep.records[1].direction)
        assertEquals(8500000L, rep.records[1].amountPaise)
    }

    @Test fun appCsvWithAmountAndType() {
        val csv = "Date,Transaction Details,Type,Amount,UTR No\n\"Dec 24, 2026 10:15 pm\",Paid to Zomato,Debit,\"₹ 320\",436512345111\nDec 25 2026,Bad row,,,\n"
        val rep = StatementImporter.import("phonepe.csv", csv, null, zone)
        assertEquals(1, rep.records.size)
        assertEquals("Zomato", rep.records[0].counterparty)
        assertEquals(32000L, rep.records[0].amountPaise)
        assertEquals(1, rep.skippedRows)
    }

    @Test fun reimportSameRowsSameHash() {
        val csv = "Date,Narration,Withdrawal,Deposit\n24/12/2026,UPI-ZEPTO-436512345000,99.00,\n"
        val a = StatementImporter.import("a.csv", csv, "1234", zone).records[0]
        val b = StatementImporter.import("renamed.csv", csv, "1234", zone).records[0]
        assertEquals(a.rawHash, b.rawHash)
    }

    @Test fun unknownCsvReportsNoHeader() {
        assertFalse(StatementImporter.import("x.csv", "foo,bar\n1,2\n").headerFound)
    }

    @Test fun categorizer() {
        assertEquals(Category.FOOD, Categorizer.categorize("swiggy8@ybl", Direction.DEBIT, Kind.PAYMENT))
        assertEquals(Category.GROCERIES, Categorizer.categorize("ZEPTO", Direction.DEBIT, Kind.PAYMENT))
        assertEquals(Category.PEOPLE, Categorizer.categorize("9876543210@ybl", Direction.DEBIT, Kind.PAYMENT))
        assertEquals(Category.PEOPLE, Categorizer.categorize("Ramesh Kumar", Direction.DEBIT, Kind.PAYMENT))
        assertEquals(Category.OTHER, Categorizer.categorize("PUBLIC WORKS DEPT", Direction.DEBIT, Kind.PAYMENT))
        assertEquals(Category.CARD_BILL, Categorizer.categorize("CRED Club", Direction.DEBIT, Kind.BILL_PAYMENT))
        assertEquals(Category.INCOME, Categorizer.categorize("ACME PVT LTD", Direction.CREDIT, Kind.PAYMENT))
        assertEquals(Category.REFUND, Categorizer.categorize("AMAZON", Direction.CREDIT, Kind.REFUND))
        assertEquals(Category.TRANSFER, Categorizer.categorize("x", Direction.DEBIT, Kind.PAYMENT, isTransfer = true))
        assertEquals(Category.SHOPPING, Categorizer.categorize("Local Shop", Direction.DEBIT, Kind.PAYMENT, overrides = mapOf(Similarity.key("local shop") to Category.SHOPPING)))
        assertEquals("Swiggy", Categorizer.displayName("swiggy8@ybl"))
        assertEquals("Rahul K", Categorizer.displayName("rahul.k@okaxis"))
    }

    private fun ts(y: Int, m: Int, d: Int, h: Int = 12) = ZonedDateTime.of(y, m, d, h, 0, 0, 0, zone).toInstant().toEpochMilli()

    @Test fun insightsSummaryExcludesTransfersBillsFailed() {
        val txns = listOf(
            TxnView(1, 50000, Direction.DEBIT, Kind.PAYMENT, Category.FOOD, "Swiggy", ts(2026, 12, 5)),
            TxnView(2, 1500000, Direction.DEBIT, Kind.BILL_PAYMENT, Category.CARD_BILL, "CRED", ts(2026, 12, 6)),
            TxnView(3, 1000000, Direction.DEBIT, Kind.PAYMENT, Category.TRANSFER, "Own", ts(2026, 12, 7)),
            TxnView(4, 30000, Direction.DEBIT, Kind.FAILED, Category.FOOD, "Zomato", ts(2026, 12, 8)),
            TxnView(5, 10000, Direction.CREDIT, Kind.REFUND, Category.REFUND, "Swiggy", ts(2026, 12, 9)),
            TxnView(6, 8500000, Direction.CREDIT, Kind.PAYMENT, Category.INCOME, "Acme", ts(2026, 12, 1)),
            TxnView(7, 99900, Direction.DEBIT, Kind.PAYMENT, Category.SHOPPING, "Amazon", ts(2026, 12, 10), excluded = true),
        )
        val s = Insights(zone).summary(txns, YearMonth.of(2026, 12))
        assertEquals(50000L, s.spentPaise)
        assertEquals(40000L, s.netSpentPaise)
        assertEquals(8500000L, s.incomePaise)
    }

    @Test fun recurringMonthlySubscription() {
        val txns = (1..4).map { i -> TxnView(i.toLong(), 64900, Direction.DEBIT, Kind.PAYMENT, Category.ENTERTAINMENT, "Netflix", ts(2026, 8 + i, 3)) } +
            TxnView(10, 2000, Direction.DEBIT, Kind.PAYMENT, Category.FOOD, "Chai", ts(2026, 12, 3))
        val r = Insights(zone).recurring(txns + TxnView(11, 64900, Direction.DEBIT, Kind.PAYMENT, Category.ENTERTAINMENT, "Netflix", ts(2026, 12, 25)))
        assertEquals(1, r.size)
        assertEquals("Netflix", r[0].merchant)
        assertEquals(30, r[0].intervalDays)
    }

    @Test fun randomFoodOrdersAreNotWeekly() {
        val amounts = listOf(41000L, 39500L, 40200L, 38800L)
        val txns = amounts.mapIndexed { i, a -> TxnView(i.toLong(), a, Direction.DEBIT, Kind.PAYMENT, Category.FOOD, "Zomato", ts(2026, 11, 1 + i * 7)) }
        assertTrue(Insights(zone).recurring(txns).isEmpty())
    }
}
