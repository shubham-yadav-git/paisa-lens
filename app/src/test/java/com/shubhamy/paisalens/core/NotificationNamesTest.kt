package com.shubhamy.paisalens.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Names from bank email and UPI app notifications: cases seen as "Unknown" on a device, and traps. */
class NotificationNamesTest {
    private val t = 1_766_550_000_000L
    private fun email(text: String, subject: String = "Payment sent", sender: String = "Kotak Bank") =
        EmailParser.parse(sender, subject, "$subject\n$text", t)
    private fun app(title: String, text: String, pkg: String = "com.google.android.apps.nbu.paisa.user") =
        NotificationParser.parse(pkg, title, text, t)

    @Test fun seenAsUnknownOnADevice() {
        assertEquals("TEST PERSON", email("Your UPI payment is done. Amount: Rs 105.00 debited from A/c XX2222 Beneficiary Name: TEST PERSON UPI Ref: 600000000105")?.counterparty)
        assertEquals("GREEN GROCERS", email("Transaction successful. Amount debited: INR 104.00 Card: XX1111 Merchant Name: GREEN GROCERS Date: 29-12-26")?.counterparty)
        assertEquals("DOMINO'S PIZZA", email("Your card XX1111 has been used for a transaction of INR 102.00 on Dec 29, 2026 at 10:15:00. Info: DOMINO'S PIZZA.")?.counterparty)
        val split = app("₹108 paid", "To Test Bakery")!!
        assertEquals("Test Bakery", split.counterparty)
        assertEquals(10800L, split.amountPaise)
    }

    @Test fun linesThatOnlyLookLikePayments() {
        listOf(
            "Paid to Swiggy. Balance ₹1,000", "Money sent to Rahul. Your wallet balance is ₹5,000",
            "Sent to Rahul? Earn ₹100 on your next payment", "Amount you sent to Rahul was returned ₹250",
            "Refund for the amount you paid to Swiggy: ₹250", "Paid to Swiggy. Cashback ₹25",
            "You paid to Swiggy and earned ₹25", "Sent to Ramesh from HDFC Bank ₹500",
        ).forEach { assertNull(it, NotificationParser.parse("com.phonepe.app", null, it, t)) }
    }

    @Test fun wordsThatAreNotPayees() {
        fun name(rest: String) = email("Rs 500 debited from A/c XX1234. $rest", "Debit alert", "HDFC Bank InstaAlerts")?.counterparty
        listOf(
            "Merchant Name: NA Date: 01-12-26", "Merchant: N/A.", "Payee Name: Not Available", "Beneficiary: Self.",
            "Paid to: UPI ID 9xyz", "Merchant: POS.", "Merchant: Online Purchase", "Merchant: Amount Rs 500",
            "Payee: InstaAlerts", "Contact us at support for help", "Visit our branches from Monday to Saturday.",
            "Never share your OTP, paid to: scammers", "This alert was sent to: SHUBHAM YADAV.",
            "This alert was sent to SHUBHAM YADAV via email.", "A copy was sent to app via netbanking.",
            "Amount paid to merchant using your card.", "Beneficiary: HDFC Bank", "Merchant: XXXXXX1234",
        ).forEach { assertNull(it, name(it)) }
    }

    @Test fun shopsWithOrdinaryWordsKeepTheirNames() {
        listOf("New Balance", "Paytm Money", "Sir Ganga Ram Hospital", "You Broadband", "24 Seven", "99 Pancakes", "HDFC Bank Credit Card")
            .forEach { assertEquals(it, app("Paid ₹500 to $it", "")?.counterparty) }
    }

    @Test fun moneySentToTheUserIsNotADebit() {
        val r = app("Money received", "Kiran has sent ₹1,000 to your HDFC Bank account")!!
        assertEquals(Direction.CREDIT, r.direction)
        assertEquals("Kiran", r.counterparty)
    }

    @Test fun advertsLimitsAndWarningsAreNotPayments() {
        listOf(
            "Thank you for using your HDFC Bank Card. You have earned Rs 500.",
            "Your card was used 5 times. Spend Rs 5,000 more to unlock a voucher.",
            "Thank you for using your HDFC Bank Credit Card. Your total limit is Rs 2,00,000.",
            "You have not made a payment of Rs 5,000 for your card. Please pay immediately.",
            "If you have made an online payment of Rs 5,000 towards your card, please ignore this message.",
        ).forEach { assertNull(it, EmailParser.parse("alerts@hdfcbank.net", "Card update", it, t)) }
        listOf(
            "Get instant credit of ₹50,000 from KreditBee", "Enjoy a line of credit of ₹5,00,000 from Fibe. Apply today",
            "Get ₹500 credited to your account on your first UPI Lite load", "₹10,000 credited to your account in 5 minutes. Get a personal loan now",
            "Credit of ₹50,000 from KreditBee is waiting. Claim now", "Invite friends. ₹200 credited to your bank account for every referral", "Get ₹100 sent to your account",
        ).forEach { assertNull(it, NotificationParser.parse("com.phonepe.app", null, it, t)) }
    }

    @Test fun withoutOtpIsNotAOneTimePassword() {
        val subject = "A charge just happened on your Credit Card without OTP"
        val r = email("Thank you for using your HDFC Bank Card XX4321 for Rs. 2,417.92 at RAZ*URBAN FURNISH on 30-10-2026 13:39:19.", subject, "HDFC Bank InstaAlerts")
        assertEquals(241792L, r?.amountPaise)
        assertEquals("RAZ*URBAN FURNISH", r?.counterparty)
        // One-time password mails stay out, the phrase or not.
        assertNull(email("482913 is your OTP for a transaction of Rs. 4,999.00 at FLIPKART on your HDFC Bank Credit Card ending 4321.", "OTP for transaction"))
        assertNull(email("482913 is your OTP to pay Rs. 4,999.00 at FLIPKART by Credit Card ending 4321.", "Never pay without OTP"))
        assertNull(email("Use OTP 482913 for Rs 4,999.00 on card ending 4321. Do not transact without OTP.", subject))
    }

    @Test fun whatCanBeDoneWithoutOtpIsNotAPayment() {
        listOf(
            "Rs 5,000 can now be paid on your card without OTP.",
            "Up to Rs 5,000 can be spent on your card without OTP.",
            "Amounts below Rs 5,000 may be debited from your account without OTP using UPI Lite.",
            "Your passcode 123456 approves Rs 500 to be debited from card XX1234. It will fail without an OTP.",
            "123456 is the secret code for Rs 500 to be debited from A/c XX1234. No debit happens without OTP.",
            "Use 123456 to approve Rs 500 to be paid on card XX1234. It will not go through without OTP.",
        ).forEach { assertNull(it, EmailParser.parse("alerts@hdfcbank.net", "Card update", "Card update\n$it", t)) }
    }

    @Test fun theOtherSideOfTheUpiPayment() {
        fun name(body: String) = email(body, "UPI alert", "HDFC Bank")?.counterparty
        assertEquals("SHARMA STORES", name("Rs 90.00 debited from your A/c XX1234 from VPA shubham@ybl (SHUBHAM YADAV) to VPA shop@okaxis (SHARMA STORES)"))
        assertEquals("RAVI KUMAR", name("Rs 90.00 credited to your A/c XX1234. Your VPA shubham@ybl (SHUBHAM YADAV) received money from VPA ravi@okaxis (RAVI KUMAR)"))
        assertEquals("shop@okaxis", name("Rs 90.00 debited from A/c XX1234 to VPA shop@okaxis Dated on 01-12-26"))
        assertEquals("shop@okaxis", name("Rs 90.00 debited from A/c XX1234 to VPA shop@okaxis Avl Bal on 01-12-26 is Rs 100"))
    }

    @Test fun aShortenedNameKeepsWhatShows() {
        for (cut in listOf("…", "...")) {
            assertEquals("SRI VEN", email("Rs.1,240.00 is debited from your Credit Card ending 4321 towards SRI VEN$cut", "Alert")?.counterparty)
            assertNull(email("Rs.1,240.00 is debited from your Credit Card ending 4321 towards SR$cut", "Alert")?.counterparty)
        }
        assertEquals("SRI VEN", app("Paid ₹500 to SRI VEN…", "")?.counterparty)
    }

    @Test fun honorificsKeepTheName() {
        assertEquals("Mr. A K Sharma", app("Paid ₹500 to Mr. A K Sharma successfully", "")?.counterparty)
        assertEquals("St. Mary's", app("Paid ₹500 to St. Mary's", "")?.counterparty)
        assertEquals("Amazon.in", app("Paid ₹500 to Amazon.in", "")?.counterparty)
    }

    @Test fun longLinesStayFast() {
        val start = System.nanoTime()
        app("", "paid to ".repeat(2500)); app("", "paid to a - ".repeat(1500))
        assertEquals(true, System.nanoTime() - start < 2_000_000_000L)
    }
}
