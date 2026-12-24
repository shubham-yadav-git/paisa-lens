package com.shubhamy.paisalens.core

import com.shubhamy.paisalens.core.Matcher.Decision
import org.junit.Assert.*
import org.junit.Test
import java.time.ZoneId

class MatcherTest {
    private val zone = ZoneId.of("Asia/Kolkata")
    private val t0 = 1_766_570_400_000L // 2025-12-24 15:30 IST
    private val min = 60_000L

    private fun rec(source: Source, amount: Long, dir: Direction, ts: Long, ref: String? = null, acct: String? = null,
                    who: String? = null, kind: Kind = Kind.PAYMENT, raw: String = "$source $amount $ts $ref $who", sender: String = "X") =
        ParsedRecord(source, sender, ts, amount, dir, kind, Channel.UPI, ref, acct, who, null, rawHashOf(source, sender, ts, raw), raw)

    private fun cand(id: Long, vararg r: ParsedRecord) = Matcher.Candidate(id, r[0].amountPaise, r[0].direction, r[0].kind, r[0].timestamp, r.toList())

    @Test fun sameRefMergesAcrossSources() {
        val sms = rec(Source.SMS, 45000, Direction.DEBIT, t0, ref = "436512345678", acct = "1234", who = "SWIGGY")
        val stmt = rec(Source.STATEMENT, 45000, Direction.DEBIT, t0 + 3 * 3600_000, ref = "436512345678")
        assertEquals(Decision.Merge(1, 100), Matcher.decide(stmt, listOf(cand(1, sms)), zone))
    }

    @Test fun sameRefSameSourceStillMerges() {
        // Some banks send two SMS for one debit (e.g. UPI app + bank).
        val a = rec(Source.SMS, 45000, Direction.DEBIT, t0, ref = "436512345678", sender = "AD-HDFCBK")
        val b = rec(Source.SMS, 45000, Direction.DEBIT, t0 + min, ref = "436512345678", sender = "AD-HDFCUP")
        assertEquals(Decision.Merge(1, 100), Matcher.decide(b, listOf(cand(1, a)), zone))
    }

    @Test fun sameRefOppositeDirectionIsTransferNotMerge() {
        val debit = rec(Source.SMS, 1000000, Direction.DEBIT, t0, ref = "436512345678", acct = "1234")
        val credit = rec(Source.SMS, 1000000, Direction.CREDIT, t0 + min, ref = "436512345678", acct = "9876")
        assertEquals(Decision.Link(1, Matcher.LinkType.TRANSFER), Matcher.decide(credit, listOf(cand(1, debit)), zone))
    }

    @Test fun reversalWithSameRefOffsets() {
        val debit = rec(Source.SMS, 30000, Direction.DEBIT, t0, ref = "436512345690")
        val rev = rec(Source.SMS, 30000, Direction.CREDIT, t0 + 30 * min, ref = "436512345690", kind = Kind.REVERSAL)
        assertEquals(Decision.Link(1, Matcher.LinkType.OFFSET), Matcher.decide(rev, listOf(cand(1, debit)), zone))
    }

    @Test fun smsAndNotificationWithoutRefMerge() {
        val sms = rec(Source.SMS, 25000, Direction.DEBIT, t0, acct = "1234", who = "swiggy8@ybl")
        val notif = rec(Source.NOTIFICATION, 25000, Direction.DEBIT, t0 + min, who = "Swiggy")
        val d = Matcher.decide(notif, listOf(cand(1, sms)), zone)
        assertTrue(d.toString(), d is Decision.Merge && d.txnId == 1L)
    }

    @Test fun twoRealChaiPaymentsSameSourceStayTwo() {
        val a = rec(Source.NOTIFICATION, 2000, Direction.DEBIT, t0, who = "Chai Point", raw = "Paid ₹20 to Chai Point#1")
        val b = rec(Source.NOTIFICATION, 2000, Direction.DEBIT, t0 + 3 * min, who = "Chai Point", raw = "Paid ₹20 to Chai Point#2")
        assertEquals(Decision.New, Matcher.decide(b, listOf(cand(1, a)), zone))
    }

    @Test fun secondChaiNotificationAfterMergedPairIsNew() {
        // txn 1 already has SMS + notification; a second identical payment arrives as SMS.
        val sms1 = rec(Source.SMS, 2000, Direction.DEBIT, t0, acct = "1234", who = "CHAI POINT")
        val n1 = rec(Source.NOTIFICATION, 2000, Direction.DEBIT, t0, who = "Chai Point")
        val sms2 = rec(Source.SMS, 2000, Direction.DEBIT, t0 + 2 * min, acct = "1234", who = "CHAI POINT", raw = "second")
        assertEquals(Decision.New, Matcher.decide(sms2, listOf(cand(1, sms1, n1)), zone))
    }

    @Test fun differentRefsNeverMerge() {
        val a = rec(Source.SMS, 2000, Direction.DEBIT, t0, ref = "111111111111")
        val b = rec(Source.STATEMENT, 2000, Direction.DEBIT, t0, ref = "222222222222")
        assertEquals(Decision.New, Matcher.decide(b, listOf(cand(1, a)), zone))
    }

    @Test fun differentAccountsNeverMerge() {
        val a = rec(Source.SMS, 50000, Direction.DEBIT, t0, acct = "1234", who = "AMAZON")
        val b = rec(Source.NOTIFICATION, 50000, Direction.DEBIT, t0 + min, acct = "9999", who = "Amazon")
        assertFalse(Matcher.decide(b, listOf(cand(1, a)), zone) is Decision.Merge)
    }

    @Test fun outsideTimeWindowIsNew() {
        val a = rec(Source.SMS, 50000, Direction.DEBIT, t0, who = "AMAZON")
        val b = rec(Source.NOTIFICATION, 50000, Direction.DEBIT, t0 + 30 * min, who = "Amazon")
        assertEquals(Decision.New, Matcher.decide(b, listOf(cand(1, a)), zone))
    }

    @Test fun statementSameDayWithoutNameAsks() {
        val sms = rec(Source.SMS, 50000, Direction.DEBIT, t0, acct = "1234", who = "AMAZON")
        val stmt = rec(Source.STATEMENT, 50000, Direction.DEBIT, t0 - 3 * 3600_000)
        assertTrue(Matcher.decide(stmt, listOf(cand(1, sms)), zone) is Decision.Ask)
    }

    @Test fun statementWithMatchingNameMerges() {
        val sms = rec(Source.SMS, 50000, Direction.DEBIT, t0, acct = "1234", who = "AMAZON")
        val stmt = rec(Source.STATEMENT, 50000, Direction.DEBIT, t0 - 3 * 3600_000, acct = "1234", who = "AMAZON PAY INDIA")
        assertTrue(Matcher.decide(stmt, listOf(cand(1, sms)), zone) is Decision.Merge)
    }

    @Test fun tieBetweenCandidatesAsks() {
        val a = rec(Source.SMS, 2000, Direction.DEBIT, t0, who = "CHAI", raw = "a")
        val b = rec(Source.SMS, 2000, Direction.DEBIT, t0, who = "CHAI", raw = "b")
        val n = rec(Source.NOTIFICATION, 2000, Direction.DEBIT, t0 + min, who = "Chai")
        assertTrue(Matcher.decide(n, listOf(cand(1, a), cand(2, b)), zone) is Decision.Ask)
    }

    @Test fun exactRawDuplicate() {
        val a = rec(Source.SMS, 2000, Direction.DEBIT, t0)
        assertEquals(Decision.Duplicate, Matcher.decide(a.copy(), listOf(cand(1, a)), zone))
    }

    @Test fun smsRedeliveryWithinMinutesIsDuplicate() {
        val a = rec(Source.SMS, 2000, Direction.DEBIT, t0, raw = "same text", sender = "AD-HDFCBK")
        val b = rec(Source.SMS, 2000, Direction.DEBIT, t0 + min, raw = "same text", sender = "AD-HDFCBK")
        assertEquals(Decision.Duplicate, Matcher.decide(b, listOf(cand(1, a)), zone))
    }

    @Test fun selfTransferWithoutRefIsSuggested() {
        val debit = rec(Source.SMS, 1000000, Direction.DEBIT, t0, acct = "1234")
        val credit = rec(Source.SMS, 1000000, Direction.CREDIT, t0 + min, acct = "9876")
        val d = Matcher.decide(credit, listOf(cand(1, debit)), zone)
        assertTrue(d.toString(), d is Decision.Ask && d.asTransfer)
    }

    @Test fun orderLinksToPaymentAtSameShop() {
        val pay = rec(Source.SMS, 129900, Direction.DEBIT, t0, acct = "5678", who = "AMAZON")
        val order = rec(Source.ORDER, 129900, Direction.DEBIT, t0 + 5 * 3600_000, who = "Amazon.in")
        assertTrue(Matcher.decide(order, listOf(cand(1, pay)), zone) is Decision.Merge)
        val otherShop = rec(Source.ORDER, 129900, Direction.DEBIT, t0 + 5 * 3600_000, who = "Flipkart")
        assertEquals(Decision.New, Matcher.decide(otherShop, listOf(cand(1, pay)), zone))
    }

    @Test fun failedRecordNeverMerges() {
        val a = rec(Source.SMS, 30000, Direction.DEBIT, t0, ref = "436512345691")
        val f = rec(Source.NOTIFICATION, 30000, Direction.DEBIT, t0, ref = "436512345691", kind = Kind.FAILED)
        assertEquals(Decision.New, Matcher.decide(f, listOf(cand(1, a)), zone))
    }
}
