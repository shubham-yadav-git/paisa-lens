package com.shubhamy.paisalens.core

import com.shubhamy.paisalens.data.TxnEntity
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDateTime
import java.time.YearMonth
import java.time.ZoneId

/** A payment no message named shows how the money moved, without becoming a merchant of its own. */
class UnnamedPaymentTest {
    private val zone = ZoneId.of("Asia/Kolkata")

    private fun title(ch: Channel, kind: Kind = Kind.PAYMENT, dir: Direction = Direction.DEBIT, name: String? = null) = Categorizer.title(name, ch, kind, dir)

    private fun txn(id: Long, month: Int, name: String?, paise: Long = 499_00, ch: Channel = Channel.UPI) = TxnEntity(
        id = id, amountPaise = paise, direction = Direction.DEBIT, kind = Kind.PAYMENT, channel = ch,
        timestamp = LocalDateTime.of(2026, month, 5, 10, 0).atZone(zone).toInstant().toEpochMilli(),
        counterparty = name, category = Category.OTHER, accountLast4 = "1234", ref = null, timeKnown = true)

    @Test fun saysHowItWasPaid() {
        assertEquals("UPI payment", title(Channel.UPI))
        assertEquals("UPI payment", title(Channel.UPI, name = " "))
        assertEquals("Card payment", title(Channel.CARD))
        assertEquals("Bank transfer", title(Channel.NETBANKING))
        assertEquals("UPI received", title(Channel.UPI, dir = Direction.CREDIT))
        assertEquals("UPI payment", title(Channel.UPI, Kind.FAILED))
        assertEquals("Unknown", title(Channel.OTHER))
    }

    @Test fun theKindSaysMoreThanTheChannel() {
        assertEquals("Cash withdrawal", title(Channel.CARD, Kind.CASH_WITHDRAWAL))
        assertEquals("Refund", title(Channel.CARD, Kind.REFUND, Direction.CREDIT))
    }

    @Test fun aNameAlwaysWins() = assertEquals("Swiggy", title(Channel.UPI, name = "swiggy8@ybl"))

    @Test fun unnamedPaymentsAreNotOneMerchant() {
        val views = (listOf(txn(1, 10, null), txn(2, 11, null), txn(3, 12, null)) + txn(4, 12, "Swiggy", 100_00) + txn(5, 12, "Zepto", 50_00))
            .map { it.toView(AccountBook.EMPTY) }
        assertEquals("UPI payment", views[0].merchant)
        assertFalse(views[0].named)
        val ins = Insights(zone)
        assertTrue(ins.recurring(views).isEmpty())
        assertTrue(TxnFilter(merchantKey = Similarity.key("UPI payment")).apply(views, zone).isEmpty())
        assertEquals(listOf("Swiggy", "Zepto"), TxnFilter().run(views, zone).chips.map { it.label })
        // Still in the month's list, and a tap on it opens those payments.
        val dec = ins.summary(views, YearMonth.of(2026, 12))
        assertEquals("UPI payment" to 499_00L, dec.topMerchants.first())
        assertEquals(setOf(3L), dec.merchantDrill("UPI payment").ids)
    }

    @Test fun aContactEmailDoesNotMakeACardPaymentUpi() {
        val r = SmsParser.parse("AD-HDFCBK", "Rs.450.00 spent on your HDFC Bank Card XX1234 on 05-12-26. Not you? Write to care@hdfcbank.com", 1_796_000_000_000L)
        assertEquals(Channel.CARD, (r as SmsParser.Result.Parsed).record.channel)
    }
}
