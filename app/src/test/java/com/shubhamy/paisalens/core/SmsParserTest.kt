package com.shubhamy.paisalens.core

import org.junit.Assert.*
import org.junit.Test

/** All samples are synthetic, modelled on common Indian bank alert formats. */
class SmsParserTest {
    private val t = 1_766_000_000_000L

    private fun parsed(sender: String, body: String): ParsedRecord {
        val r = SmsParser.parse(sender, body, t)
        assertTrue("expected parsed for: $body but was $r", r is SmsParser.Result.Parsed)
        return (r as SmsParser.Result.Parsed).record
    }

    @Test fun hdfcUpiDebit() {
        val r = parsed("AD-HDFCBK", "Sent Rs.250.00 From HDFC Bank A/C *1234 To SWIGGY On 24/12/26 Ref 436512345678 Not You? Call 18002586161/SMS BLOCK UPI to 7308080808")
        assertEquals(25000L, r.amountPaise)
        assertEquals(Direction.DEBIT, r.direction)
        assertEquals("436512345678", r.ref)
        assertEquals("1234", r.accountLast4)
        assertEquals("SWIGGY", r.counterparty)
        assertEquals(Channel.UPI, r.channel)
        assertEquals(Kind.PAYMENT, r.kind)
    }

    @Test fun hdfcUpiCreditFromVpa() {
        val r = parsed("VM-HDFCBK", "Credit Alert! Rs.5,000.00 credited to HDFC Bank A/c XX1234 on 24-12-26 from VPA rahul.k@okaxis (UPI 436512345679)")
        assertEquals(500000L, r.amountPaise)
        assertEquals(Direction.CREDIT, r.direction)
        assertEquals("436512345679", r.ref)
        assertEquals("rahul.k@okaxis", r.counterparty)
    }

    @Test fun sbiAmountWithoutCurrency() {
        val r = parsed("JD-SBIUPI-S", "Dear UPI user A/C X1234 debited by 120.0 on date 24Dec26 trf to ZOMATO Refno 436512345680. If not u? call 1800111109. -SBI")
        assertEquals(12000L, r.amountPaise)
        assertEquals(Direction.DEBIT, r.direction)
        assertEquals("ZOMATO", r.counterparty)
        assertEquals("436512345680", r.ref)
        assertEquals("1234", r.accountLast4)
    }

    @Test fun iciciDebitFirstVerbWins() {
        val r = parsed("AX-ICICIT", "ICICI Bank Acct XX123 debited for Rs 450.00 on 24-Dec-26; AMAZON credited. UPI:436512345682. Call 18002662 for dispute.")
        assertEquals(Direction.DEBIT, r.direction)
        assertEquals(45000L, r.amountPaise)
        assertEquals("AMAZON", r.counterparty)
        assertEquals("436512345682", r.ref)
        assertEquals("123", r.accountLast4)
    }

    @Test fun axisP2mNarration() {
        val r = parsed("AD-AXISBK", "INR 999.00 debited A/c no. XX1234 24-12-26, 10:15:30 UPI/P2M/436512345683/NETFLIX Not you? SMS BLOCKUPI Cust ID to 919951860002 Axis Bank")
        assertEquals("436512345683", r.ref)
        assertEquals("NETFLIX", r.counterparty)
    }

    @Test fun cardSpendIgnoresBalance() {
        val r = parsed("BZ-HDFCBK", "Spent Rs.2,000 On HDFC Bank Card 5678 At FLIPKART On 2026-12-24:10:15:00 Bal Rs.48,000")
        assertEquals(200000L, r.amountPaise)
        assertEquals(4800000L, r.balancePaise)
        assertEquals("5678", r.accountLast4)
        assertEquals(Channel.CARD, r.channel)
        assertEquals("FLIPKART", r.counterparty)
    }

    @Test fun balanceFirstStillFindsTxnAmount() {
        val r = parsed("AD-KOTAKB", "Avl Bal Rs 10,000.00. Rs 300.00 debited from Kotak Bank a/c XX9876 to zepto@axl on 24-12-26 UPI Ref 436512345699")
        assertEquals(30000L, r.amountPaise)
        assertEquals(1000000L, r.balancePaise)
        assertEquals("zepto@axl", r.counterparty)
    }

    @Test fun reversalIsCredit() {
        val r = parsed("AD-HDFCBK", "Rs.300.00 credited to your A/c XX1234 towards reversal of UPI txn Ref 436512345690")
        assertEquals(Kind.REVERSAL, r.kind)
        assertEquals(Direction.CREDIT, r.direction)
        assertEquals("436512345690", r.ref)
    }

    @Test fun failedPayment() {
        val r = parsed("AD-SBIUPI", "Your UPI transaction of Rs 300 to xyz@ybl from A/c X1234 has failed. Ref 436512345691")
        assertEquals(Kind.FAILED, r.kind)
    }

    @Test fun refundToCard() {
        val r = parsed("AD-SBICRD", "Refund of Rs.499 from AMAZON credited to your SBI Credit Card ending 5678")
        assertEquals(Kind.REFUND, r.kind)
        assertEquals(Direction.CREDIT, r.direction)
    }

    @Test fun cardBillPaymentReceived() {
        val r = parsed("AD-ICICIC", "Payment of Rs.15,000.00 has been received towards your ICICI Bank Credit Card XX5678. Thank you.")
        assertEquals(Kind.BILL_PAYMENT, r.kind)
        assertEquals(Direction.CREDIT, r.direction)
    }

    @Test fun billPaidViaCred() {
        val r = parsed("AD-HDFCBK", "Sent Rs.15000.00 From HDFC Bank A/C *1234 To CRED Club On 24/12/26 Ref 436512345692")
        assertEquals(Kind.BILL_PAYMENT, r.kind)
        assertEquals(Direction.DEBIT, r.direction)
    }

    @Test fun atmWithdrawal() {
        val r = parsed("AD-SBIINB", "Rs.2000 withdrawn from A/c XX1234 at SBI ATM S1AW000123 on 24Dec26. Avl Bal Rs.8000")
        assertEquals(Kind.CASH_WITHDRAWAL, r.kind)
        assertEquals(200000L, r.amountPaise)
    }

    @Test fun indianGroupingLargeAmount() {
        val r = parsed("AD-HDFCBK", "Rs.1,23,456.50 credited to A/c XX1234 by NEFT from ACME PVT LTD on 24-12-26")
        assertEquals(12345650L, r.amountPaise)
        assertEquals(Channel.NETBANKING, r.channel)
    }

    @Test fun ignoresOtpPromoRequestsAndReminders() {
        val ignored = listOf(
            "AD-HDFCBK" to "123456 is your OTP for txn of Rs 500 at AMAZON. Do not share.",
            "AD-HDFCBK" to "Get a pre-approved loan of Rs 5,00,000 instantly! Apply now",
            "AD-PHONPE" to "rahul@ybl has requested money Rs 200 from you on PhonePe",
            "AD-ICICIC" to "Your credit card bill of Rs 12,000 is due on 30-12-26",
            "AD-HDFCBK" to "Rs 999 will be debited from A/c XX1234 on 01-01-27 towards e-mandate NETFLIX",
            "AD-SBIINB" to "Avl bal in A/c XX1234 is Rs 5,000.00 as on 24-12-26",
        )
        for ((s, b) in ignored) assertEquals(b, SmsParser.Result.Ignored, SmsParser.parse(s, b, t))
    }

    @Test fun neverReadsPersonalSms() {
        assertEquals(SmsParser.Result.Ignored, SmsParser.parse("+919876543210", "Sent you Rs 500 for dinner, debited from my a/c", t))
        assertEquals(SmsParser.Result.Ignored, SmsParser.parse("9876543210", "Rs 500 credited", t))
    }

    @Test fun rawHashStableAndDistinct() {
        val a = parsed("AD-HDFCBK", "Sent Rs.20.00 From HDFC Bank A/C *1234 To CHAI POINT On 24/12/26")
        val b = SmsParser.parse("AD-HDFCBK", "Sent Rs.20.00 From HDFC Bank A/C *1234 To CHAI POINT On 24/12/26", t) as SmsParser.Result.Parsed
        val c = SmsParser.parse("AD-HDFCBK", "Sent Rs.20.00 From HDFC Bank A/C *1234 To CHAI POINT On 24/12/26", t + 60_000) as SmsParser.Result.Parsed
        assertEquals(a.rawHash, b.record.rawHash)
        assertNotEquals(a.rawHash, c.record.rawHash)
    }

    @Test fun amountFormatting() {
        assertEquals("₹1,23,456.50", Amounts.format(12345650))
        assertEquals("₹999", Amounts.format(99900))
        assertEquals("₹0.05", Amounts.format(5))
        assertEquals(1050L, Amounts.toPaise("10.5"))
    }
}
