package com.shubhamy.paisalens.core

import org.junit.Assert.*
import org.junit.Test

/** Payments whose footer sounds like something else, and messages that only sound like payments. All invented. */
class SmsRealPaymentTest {
    private fun parse(body: String, sender: String = "VM-HDFCBK") = SmsParser.parse(sender, body, 1_766_550_000_000L)

    private fun paid(rupees: String, dir: Direction, body: String, kind: Kind? = Kind.PAYMENT, sender: String = "VM-HDFCBK"): String? {
        val r = (parse(body, sender) as? SmsParser.Result.Parsed)?.record ?: return "not read: $body"
        val want = Amounts.toPaise(rupees)
        return if (r.amountPaise != want || r.direction != dir || kind != null && r.kind != kind) "${r.direction} ${r.amountPaise} ${r.kind}, wanted $dir $want $kind: $body" else null
    }
    private fun out(rupees: String, body: String, kind: Kind? = Kind.PAYMENT) = paid(rupees, Direction.DEBIT, body, kind)
    private fun into(rupees: String, body: String, kind: Kind? = Kind.PAYMENT) = paid(rupees, Direction.CREDIT, body, kind)
    private fun none(body: String, sender: String = "VM-HDFCBK") =
        (parse(body, sender) as? SmsParser.Result.Parsed)?.record?.let { "recorded ${it.direction} ${it.amountPaise} ${it.kind}: $body" }
    private fun silent(body: String) = if (parse(body) == SmsParser.Result.Ignored) null else "kept (${parse(body)}): $body"
    private fun check(vararg p: String?) = p.filterNotNull().let { if (it.isNotEmpty()) fail("${it.size} wrong:\n" + it.joinToString("\n")) }

    @Test fun footersDoNotHideAPayment() = check(
        out("1850", "Rs.1,850.00 debited from A/c XX4821 on 12-12-26 to VPA freshmart@ybl (UPI Ref 636212340001). Never share your OTP/PIN with anyone."),
        out("1850", "Rs.1,850.00 debited from A/c XX4821 to freshmart@ybl. Bank never asks for OTP"),
        out("2499", "INR 2,499.00 spent on ICICI Bank Card XX4002 on 12-Dec-26 at CROMA. Avl Lmt INR 1,20,000. Check offers on iMobile app"),
        out("640", "INR 640.00 debited A/c no. XX1234 12-12-26 CAFE MONDO Not you? https://bit.ly/axblock"),
        out("649", "Rs.649.00 debited from A/c XX4821 towards NETFLIX UPI Mandate. UPI Ref 636212340002"),
        out("199", "Your account XX789 has been debited with Rs 199.00 on 12-12-26 for SPOTIFY as per e-mandate. RRN 636212340003"),
        out("5000", "Rs.5,000.00 debited from A/c XX4821 for your scheduled SIP in BLUECHIP FUND"),
        out("12450", "Rs.12,450.00 debited from A/c XX4821 towards EMI due on 05-Dec-26 for Loan"),
        into("85000", "Rs 85,000.00 credited to A/c XX4821 on 01-12-26. Info: SALARY. Pre-approved loan offers await you."),
    )

    @Test fun askingOfferingAndPromisingAreNotPayments() = check(
        none("Rs 50,000 is ready to be credited to your account XX4821. Click http://x.co/a"),
        none("Your loan request of Rs 2,00,000 is approved! Amount will be credited to A/c XX4821"),
        none("Get Rs 5,00,000 credited to A/c XX4821 today. Pre-approved loan, apply now"),
        none("Rs 10,000 bonus credited to your wallet! Play now", "AD-RUMMYX"),
        none("Salary of Rs 85,000 will be credited tomorrow to A/c XX4821"),
        none("Payments up to Rs 5,000 can now be paid on your Card XX5678 without OTP"),
        none("Rs 5,000 can now be paid on your Credit Card XX5678 without OTP"),
        none("Reminder: Rs.649.00 to be debited from A/c XX4821 on 05-01-27 for NETFLIX e-mandate"),
        none("If Rs 500 was debited from A/c XX4821 for a failed txn, it will be refunded in 5 days"),
        none("You have won Rs 5,000! Claim now to get it credited to A/c XX4821"),
        none("Offer: spend Rs 2,000 on Card XX5678 and get Rs 200 cashback"),
    )

    @Test fun oneTimePasswordsAreNeverKept() = check(
        silent("482910 is the OTP for Rs 2,000.00 to be debited from A/c XX4821. Do not share."),
        silent("Your OTP is 482910 for txn of INR 2,000.00 at AMAZON on Card XX5678"),
        silent("OTP for Rs 900 spent on Card XX5678 is 482910"),
        silent("INR 900.00 debited from A/c XX4821 needs approval. OTP: 482910"),
    )

    @Test fun billersReceiptsAreNotIncome() = check(
        none("We have received your payment of Rs 1,240 towards electricity bill of CA 100200300. Thank you", "VM-BESCOM"),
        none("Dear Policyholder, premium of Rs 18,500 received for policy 123456789. Receipt will be emailed", "VM-LICIND"),
        none("Recharge successful. Rs 299.00 received for 9800000001", "VK-TELCOM"),
        into("700", "Payment of Rs 700 received in your A/c XX4821 from rohan@okaxis UPI Ref 636212340009"),
    )

    @Test fun bouncedAndFailedMoveNothing() = check(
        out("12450", "NACH debit of Rs 12,450.00 from A/c XX4821 returned due to insufficient funds.", Kind.FAILED),
        none("Refund of Rs 499 for order 1122 has been initiated and will be credited in 5-7 days", "VM-FLPKRT"),
        out("500", "Your UPI txn of Rs 500 from A/c XX4821 has failed. If debited, amount shall be refunded", Kind.FAILED),
        out("320", "Rs.320.00 debited from A/c XX4821 to METRO. If transaction failed, amount will be refunded."),
        "a returned cheque counted".takeIf { (parse("Cheque no 112233 for Rs 25,000 deposited in A/c XX4821 returned unpaid.") as? SmsParser.Result.Parsed)?.record?.kind.let { k -> k != null && k != Kind.FAILED } },
    )

    @Test fun wordsAboutTheDealDoNotChangeIt() = check(
        out("2000", "Rs 2,000.00 paid from A/c XX4821 to GOA STAYS (non-refundable booking)"),
        out("10000", "Rs 10,000.00 debited from A/c XX4821 towards refundable deposit"),
        into("5000", "Dear Dr. Mehta, your A/c XX4821 is credited with Rs 5,000.00 on 12-12-26"),
        into("300", "Your Debit Card XX9999 a/c XX4821 credited with Rs 300 cashback", null),
        out("450", "Rs.450 debited from A/c XX4821 to CAFE. Never share your ATM PIN"),
    )

    @Test fun theBalanceOrLimitIsNeverTheAmount() = check(
        out("500", "Bal in your a/c XX1122 is Rs.9,100.00 after Rs.500.00 debited on 12-12-26"),
        none("Your A/c XX4321 is debited. Balance in A/c XX4321 is Rs 45,000.00 CR"),
        none("Balance in your A/c XX4821 as of yesterday: Rs 56,000.00. Any credited amount reflects after clearing"),
        none("TRY 450.00 spent on HDFC Bank Card 5678 at ISTANBUL CAFE. Avl Cr Limit: Rs 1,40,000"),
        none("Rs 1.5 Lakh credited to A/c XX4821"),
    )

    @Test fun aLoanNumberIsNotAPaymentReference() {
        val r = (parse("Rs.3,210.00 debited from A/c XX4821 towards EMI of Loan Ref No 445566778") as SmsParser.Result.Parsed).record
        assertNull(r.ref)
    }

    // ---- from the review of these rules ----

    @Test fun oneTimePasswordsInEveryLayout() = check(
        silent("OTP 482910 for Rs 2,000 spent on Card XX5678. Do not share"),
        silent("One time password (OTP) is 482910 for Rs 2,000 debited from A/c XX4821"),
        silent("OTP is: 482910. Rs 2,000 debited from A/c XX4821"),
        silent("Use OTP 482910 for Rs 2,000 debited from A/c XX4821"),
        silent("482-910 is the OTP for Rs 2,000 debited from A/c XX4821"),
        silent("Your verification code 482910. Rs 2,000 debited from A/c XX4821"),
        silent("OTP 482910. Rs 2,000 debited from A/c XX4821. Daily limit Rs 1.5 lakh"),
        silent("Rs 2,000 debited from A/c XX4821. Do not share OTP 482910 with anyone"),
        silent("482910 is the secret code for Rs 2,000 debited from A/c XX4821"),
        silent("482910 for Rs 2,000 debited from A/c XX4821. Never share your OTP"),
        out("2000", "Rs 2,000.00 debited from A/c XX4821 to SHOP. Beware of OTP fraud"),
        out("2000", "Rs 2,000.00 spent on Card XX5678 at SHOP. Txn done without OTP"),
    )

    @Test fun dressedUpNonPayments() = check(
        none("Rs 5,00,000 credited to A/c XX4821 in 2 minutes! Pre-approved loan, apply now"),
        none("Get flat Rs 500 credited to A/c XX4821. Offer ends today"),
        none("Loan of Rs 3,00,000 sanctioned. Rs 3,00,000 credited to A/c XX4821 after e-sign. Apply now"),
        none("ROHAN has requested money. On approval Rs 500 debited from A/c XX4821"),
        none("A/c XX4821 will be auto-debited with Rs 649 for NETFLIX"),
        none("Card XX5678 statement is generated. Total due Rs 8,000. Last payment received Rs 5,000 on 02-12-26"),
        none("Rs 12,000 spent on Card XX5678 has been converted into EMI"),
        none("If Rs.500 was debited from A/c XX4821, it will come back in 5 days"),
        none("Rs 500 has not been debited from A/c XX4821"),
        none("Rs 649 is to be auto-debited from A/c XX4821"),
        into("85000", "Rs 85,000 credited to A/c XX4821 on 01-12-26. Info: SALARY. Get pre-approved loan"),
    )

    @Test fun theFirstAmountIsThePayment() = check(
        out("500", "A/c XX4821 Bal: INR 9,100.00 Debited INR 500.00"),
        out("500", "A/c XX4821 Avl Bal Rs 9,100.00 Debited Rs 500.00"),
        out("1000", "Rs 1,000.00 withdrawn from A/c XX4821. A fee of Rs 20 debited", null),
        out("500", "Rs 500.00 + GST Rs 90.00 debited from A/c XX4821"),
        out("700", "Rs 700.00 debited from A/c XX4821 to SHOP. Loans upto Rs 5 lakhs"),
    )

    @Test fun paymentsReadBeforeStayRead() = check(
        into("85000", "Rs 85,000 credited to your savings account. Info: SALARY"),
        into("900", "Rs 900 credited to Acct **21"),
        into("900", "INR 900 credited to A/c X21"),
        into("900", "Rs 900 received from Rohan via UPI"),
        into("900", "Payment of Rs 900 received from Rohan via UPI"),
        out("700", "Rs 700.00 debited from A/c XX4821 to SHOP. PIN Code - 400001"),
        out("700", "Rs 700.00 debited from A/c XX4821 to SHOP. Branch code: 004821"),
        out("590", "Rs 590.00 debited from A/c XX4821 towards cheque return charges due to insufficient funds"),
        out("295", "Rs 295.00 debited from A/c XX4821 for ECS bounced charges"),
        into("499", "Refund of Rs 499 has been processed to your Card XX5678", Kind.REFUND),
        out("499", "Rs 499.00 debited from A/c XX4821 to SHOP. Refund if any will be credited. Never share OTP"),
    )

    // ---- from the second review ----

    @Test fun codesToTypeIn() = check(
        silent("To complete payment of Rs 2,000 from A/c XX4821, enter 482910. Do not share this OTP"),
        silent("Enter 482910 to authorise Rs 2,000 from A/c XX4821. Never share OTP"),
        silent("Hi, use 482910 for Rs 2,000 debited A/c XX4821. Never share OTP"),
        silent("Your code is 482910 to approve payment of Rs 2,000 from A/c XX4821"),
        silent("Your auth code is 482910. Rs 2,000 debited from A/c XX4821"),
        silent("OTPis 482910. Rs 2,000 debited from A/c XX4821"),
        silent("OTP482910 for Rs 2,000 debited from A/c XX4821"),
        silent("482910 is your code. Rs 2,000 paid from A/c XX4821"),
        out("2000", "Rs 2,000.00 debited from A/c XX4821 to SHOP. OTP/PIN should not be shared"),
        out("2000", "Rs 2,000.00 debited from A/c XX4821 to SHOP. Bank never calls for OTP"),
        out("2000", "Rs 2,000.00 debited from A/c XX4821 to SHOP. OTP is never asked by the bank"),
    )

    @Test fun offersAroundAPayment() = check(
        out("500", "Pre-approved loan of Rs 50,000 for you. Rs 500 debited from A/c XX4821"),
        out("500", "Win Rs 1,000 cashback! Rs 500 debited from A/c XX4821 to SHOP"),
        none("Rs 5,00,000 credited to A/c XX4821 in 2 minutes! Pre-approved loan, apply now. Valid till 31-12-26"),
        into("499", "Rs 499 debited from A/c XX4821 on 01-12-26 has been credited back as refund", Kind.REFUND),
    )
}
