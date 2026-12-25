package com.shubhamy.paisalens.core

import com.shubhamy.paisalens.core.AiValidation.Reason
import com.shubhamy.paisalens.core.AiValidation.Result
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

/** The model is a fake that returns fixed answers: the validation layer is what's tested. */
class AiValidationTest {
    private val zone = ZoneId.of("Asia/Kolkata")
    private val ts = LocalDate.of(2026, 12, 23).atTime(11, 5).atZone(zone).toInstant().toEpochMilli()
    private val kotak = "Your Kotak A/c x5521 has a txn of INR 1,180.00 at IRCTC on 23-12-2026. Not you? Call 18602662666"
    private val idfc = "A/C XX7710: INR 2,500.00 trf to RAHUL S, IMPS ref 436512349911. Bal INR 41,220.10"

    private class FakeReader(val answer: AiCandidate?, val status: AiStatus = AiStatus.AVAILABLE) : MessageReader {
        override suspend fun status() = status
        override suspend fun read(text: String, sender: String, timestamp: Long) = answer
    }

    private fun ok(amount: String? = "1,180.00", dir: String? = "DEBIT", merchant: String? = "IRCTC", date: String? = "23-12-2026",
                   last4: String? = "5521", kind: String? = "payment", conf: Double = 0.9, tx: Boolean = true) =
        AiCandidate(tx, amount, dir, merchant, date, last4, kind, conf)

    private fun check(c: AiCandidate?, text: String = kotak, sender: String = "JM-KOTAKB"): Result = runBlocking {
        val read = FakeReader(c).read(text, sender, ts) ?: return@runBlocking Result.Rejected(Reason.NOT_TRANSACTION)
        AiValidation.validate(read, text, sender, ts, rawHashOf(Source.SMS, sender, ts, text), zone)
    }

    private fun accepted(r: Result) = (r as Result.Accepted).record
    private fun reason(r: Result) = (r as Result.Rejected).reason

    @Test fun correctReadIsAcceptedWithTheSkippedMessagesIdentity() {
        val r = accepted(check(ok()))
        assertEquals(1_180_00L, r.amountPaise)
        assertEquals(Direction.DEBIT, r.direction)
        assertEquals("IRCTC", r.counterparty)
        assertEquals("5521", r.accountLast4)
        assertEquals(Source.SMS, r.source)
        assertEquals("JM-KOTAKB", r.sender)
        assertEquals(ts, r.timestamp)
        assertEquals(kotak, r.raw)
        assertEquals(rawHashOf(Source.SMS, "JM-KOTAKB", ts, kotak), r.rawHash)
        assertEquals("₹1,180 to IRCTC · debit · Kotak ••5521 · 23 Dec", AiValidation.preview(r, "Kotak ••5521", zone))
    }

    @Test fun amountForms() {
        assertEquals(1_180_00L, accepted(check(ok(amount = "₹1180"))).amountPaise)
        assertEquals(1_180_00L, accepted(check(ok(amount = "INR 1,180.00"))).amountPaise)
        assertEquals(2_500_00L, accepted(check(ok(amount = "2,500.00", merchant = "RAHUL S", last4 = "7710", date = null), idfc, "VK-IDFCFB")).amountPaise)
        assertEquals(436512349911L, SmsParser.refOf(idfc)?.toLong())
    }

    @Test fun inventedAmountIsRejected() {
        assertEquals(Reason.AMOUNT_NOT_IN_TEXT, reason(check(ok(amount = "1,500.00"))))
        assertEquals(Reason.NO_AMOUNT, reason(check(ok(amount = null))))
        assertEquals(Reason.NO_AMOUNT, reason(check(ok(amount = "about a thousand"))))
    }

    @Test fun amountInTextButNotTheTransactionsIsRejected() {
        // The balance is in the text, but it's not the amount that moved.
        assertEquals(Reason.AMOUNT_NOT_IN_TEXT, reason(check(ok(amount = "41,220.10", merchant = null, last4 = null, date = null), idfc, "VK-IDFCFB")))
        // Nor are the account digits.
        assertEquals(Reason.AMOUNT_NOT_IN_TEXT, reason(check(ok(amount = "5521"))))
    }

    @Test fun merchantAndAccountNotInTextAreDropped() {
        val r = accepted(check(ok(merchant = "Indian Railways", last4 = "9999")))
        assertNull(r.counterparty)
        assertNull(r.accountLast4)
        assertNull(accepted(check(ok(merchant = "IR"))).counterparty)
        assertEquals("irctc", accepted(check(ok(merchant = "irctc"))).counterparty)
    }

    @Test fun dateNotInTextIsIgnoredAndTextDateWins() {
        assertEquals(ts, accepted(check(ok(date = "1 Jan 2026"))).timestamp)
        // A message that names an older day is placed on that day.
        val old = kotak.replace("23-12-2026", "10-12-2026")
        val r = accepted(check(ok(date = "10-12-2026"), old))
        assertEquals(LocalDate.of(2026, 12, 10), java.time.Instant.ofEpochMilli(r.timestamp).atZone(zone).toLocalDate())
    }

    @Test fun directionConflictIsRejected() {
        val credited = "Rs.500.00 credited to A/c XX1234 by RAHUL K on 23-12-26"
        assertEquals(Reason.DIRECTION_CONFLICT, reason(check(ok(amount = "500.00", dir = "DEBIT", merchant = null, last4 = "1234", date = null), credited)))
        assertEquals(Direction.CREDIT, accepted(check(ok(amount = "500.00", dir = "CREDIT", merchant = "RAHUL K", last4 = "1234", date = null), credited)).direction)
        assertEquals(Reason.DIRECTION_CONFLICT, reason(check(ok(dir = "SIDEWAYS"))))
    }

    @Test fun lowConfidenceWithoutAnExplicitWordIsRejected() {
        // "has a txn of": no debit/credit word.
        assertEquals(Reason.LOW_CONFIDENCE, reason(check(ok(conf = 0.6))))
        assertEquals(Direction.DEBIT, accepted(check(ok(conf = 0.8))).direction)
    }

    @Test fun otpPromoBalanceAndDuesAreNeverAdded() {
        val otp = "Your OTP for txn of Rs 1,180.00 at IRCTC is 482913. Do not share."
        val promo = "Congratulations! Pre-approved loan of Rs 5,00,000 credited instantly. Apply now bit.ly/xyz"
        val balance = "Avl Bal in A/c XX1234 is Rs 52,300.00 as on 23-12-26"
        val dues = "Total amount due Rs 23,456.00 on your card XX4002 is due on 26-12-26"
        assertEquals(Reason.NOT_ALLOWED, reason(check(ok(merchant = null, last4 = null, date = null), otp)))
        assertEquals(Reason.NOT_ALLOWED, reason(check(ok(amount = "5,00,000", dir = "CREDIT", merchant = null, last4 = null, date = null), promo)))
        assertEquals(Reason.NOT_ALLOWED, reason(check(ok(amount = "52,300.00", merchant = null, last4 = "1234", date = null, conf = 1.0), balance)))
        assertEquals(Reason.NOT_ALLOWED, reason(check(ok(amount = "23,456.00", merchant = null, last4 = "4002", date = null), dues)))
        assertEquals(Reason.NOT_TRANSACTION, reason(check(ok(tx = false))))
    }

    @Test fun kinds() {
        assertEquals(Kind.REFUND, accepted(check(ok(amount = "500.00", dir = "CREDIT", kind = "refund", merchant = null, last4 = null, date = null),
            "Refund of Rs.500.00 from AMAZON credited to A/c XX9876")).kind)
        assertEquals(Kind.PAYMENT, accepted(check(ok(kind = "something else"))).kind)
    }

    @Test fun parsesModelAnswers() {
        val c = AiValidation.parseAnswer("Sure! ```json\n{\"isTransaction\": true, \"amount\": \"1,180.00\", \"direction\": \"DEBIT\", \"merchant\": null, \"date\": \"23-12-2026\", \"accountLast4\": \"5521\", \"kind\": \"payment\", \"confidence\": 0.92}\n```")!!
        assertEquals(ok(merchant = null, conf = 0.92), c)
        assertNull(AiValidation.parseAnswer("I can't help with that."))
        assertNull(AiValidation.parseAnswer("{not json"))
    }

    @Test fun availabilityOffHidesTheUi() = runBlocking {
        assertFalse(AiUi.showActions(FakeReader(null, AiStatus.UNAVAILABLE).status(), enabled = true))
        assertFalse(AiUi.showActions(FakeReader(null, AiStatus.DOWNLOADING).status(), enabled = true))
        assertFalse(AiUi.showActions(FakeReader(null, AiStatus.AVAILABLE).status(), enabled = false))
        assertTrue(AiUi.showActions(FakeReader(null, AiStatus.AVAILABLE).status(), enabled = true))
        assertFalse(NoMessageReader.isAvailable())
        assertEquals("Not supported on this phone", AiUi.statusText(AiStatus.UNAVAILABLE))
    }

    @Test fun cardNamesAreNotDirections() {
        val card = "Txn of INR 1,180.00 at IRCTC on Kotak Credit Card x5521 on 23-12-2026"
        assertEquals(Direction.DEBIT, accepted(check(ok(), card)).direction)
        // "Credit Card" is not a credit word: no explicit word, so an unsure CREDIT is refused.
        assertEquals(Reason.LOW_CONFIDENCE, reason(check(ok(dir = "CREDIT", conf = 0.6), card)))
        val spent = "Rs 500.00 spent on HDFC Bank Credit Card XX4002 at AMAZON on 23-12-26"
        assertEquals(Reason.DIRECTION_CONFLICT, reason(check(ok(amount = "500.00", dir = "CREDIT", merchant = null, last4 = null, date = null), spent)))
        assertEquals(Direction.DEBIT, accepted(check(ok(amount = "500.00", merchant = "AMAZON", last4 = "4002", date = null), spent)).direction)
        // A limit-only message is not a movement.
        val limit = "Available credit limit on your card XX4002 is Rs 1,20,000.00"
        assertEquals(Reason.NOT_ALLOWED, reason(check(ok(amount = "1,20,000.00", merchant = null, last4 = null, date = null, conf = 1.0), limit)))
    }

    @Test fun bothWordsTheFirstOneDecides() {
        val both = "Rs.750.00 debited from A/c XX1234 and credited to RAHUL K (UPI Ref 512345678901)"
        assertEquals(Direction.DEBIT, accepted(check(ok(amount = "750.00", merchant = "RAHUL K", last4 = "1234", date = null), both)).direction)
        assertEquals(Reason.DIRECTION_CONFLICT, reason(check(ok(amount = "750.00", dir = "CREDIT", merchant = null, last4 = null, date = null), both)))
        val toYou = "Rs 300.00 sent to your A/c XX1234 by PRIYA"
        assertEquals(Reason.DIRECTION_CONFLICT, reason(check(ok(amount = "300.00", merchant = null, last4 = null, date = null), toYou)))
    }

    @Test fun yearPhoneAndRefAreNotAmounts() {
        assertEquals(Reason.AMOUNT_NOT_IN_TEXT, reason(check(ok(amount = "2026"))))
        assertEquals(Reason.AMOUNT_NOT_IN_TEXT, reason(check(ok(amount = "23"))))
        assertEquals(Reason.AMOUNT_NOT_IN_TEXT, reason(check(ok(amount = "18602662666"))))
        assertEquals(Reason.AMOUNT_NOT_IN_TEXT, reason(check(ok(amount = "436512349911", merchant = null, last4 = null, date = null), idfc, "VK-IDFCFB")))
        // No currency marker at all: a bare figure is accepted.
        val bare = "A/c XX1234 debited by 500.00 on 23-12-26 towards ELECTRICITY"
        assertEquals(500_00L, accepted(check(ok(amount = "500.00", merchant = null, last4 = "1234", date = null), bare)).amountPaise)
    }
}
