package com.shubhamy.paisalens.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.BufferedReader
import java.io.StringReader

/** Same cases as the iOS EmailParserTests, plus the Takeout .mbox reader and notification text. */
class EmailParserTest {
    private val t = 1_766_570_400_000L

    private val hdfcAlert = """
        Dear Customer,

        Rs.499.00 has been debited from account **1234 to VPA swiggy@icici SWIGGY on 24-12-26. Your UPI transaction reference number is 436512345678.

        If you did not authorize this transaction, please report it immediately by calling 18002586161 or SMS BLOCK UPI to 7308080808.

        Warm Regards,
        HDFC Bank

        Never share your OTP, PIN or password with anyone. HDFC Bank never asks for these details. This is a system-generated email, please do not reply.
    """.trimIndent()

    private val creditHtml = """<html><head><style>p{color:#333}</style></head><body><p>Dear Customer,</p>
        <p>Your A/c XX5678 is credited with INR 85,000.00 on 01-12-26 by NEFT from ACME PVT LTD. Avl Bal: INR 1,02,345.00</p>
        <p>Get exciting offers on our credit cards. <a href="#">Click here</a></p></body></html>"""

    private val amazonOrder = """
        Hello Shubham,
        Thank you for your order. We'll send a confirmation when your item ships.
        Order #408-1234567-1234567
        boAt Rockerz 450 Bluetooth Headphones
        Quantity: 1
        Order Total: ₹1,299.00
    """.trimIndent()

    @Test fun bankAlertWithSafetyFooter() {
        val r = EmailParser.parse("HDFC Bank InstaAlerts <alerts@hdfcbank.net>", "You have done a UPI txn. Check details!", hdfcAlert, t)!!
        assertEquals(49900L, r.amountPaise)
        assertEquals(Direction.DEBIT, r.direction)
        assertEquals(Source.NOTIFICATION, r.source)
        assertEquals("email:hdfcbank.net", r.sender)
        assertEquals("436512345678", r.ref)
    }

    @Test fun htmlCreditWithPromoLine() {
        val r = EmailParser.parse("alerts@icicibank.com", "Transaction alert", creditHtml, t)!!
        assertEquals(8_500_000L, r.amountPaise)
        assertEquals(Direction.CREDIT, r.direction)
        assertEquals("5678", r.accountLast4)
    }

    @Test fun orderConfirmationAndShippedMailCollapse() {
        val a = EmailParser.parse("auto-confirm@amazon.in", "Your Amazon.in order #408-1234567-1234567", amazonOrder, t)!!
        assertEquals(Source.ORDER, a.source); assertEquals(129900L, a.amountPaise); assertEquals("Amazon", a.counterparty)
        val shipped = amazonOrder.replace("Thank you for your order. We'll send a confirmation when your item ships.", "Your order has shipped and will arrive Friday.")
        val b = EmailParser.parse("shipment-tracking@amazon.in", "Shipped: boAt Rockerz", shipped, t + 86_400_000)!!
        assertEquals(a.rawHash, b.rawHash)
    }

    @Test fun dropsNonTransactionMail() {
        assertNull(EmailParser.parse("offers@hdfcbank.net", "Exclusive offer: Rs.500 cashback on UPI", "Pay Rs.100 via UPI and get cashback up to Rs.500 on your account. Click here.", t))
        assertNull(EmailParser.parse("estatement@icicibank.com", "Your credit card statement", "Total amount due Rs.12,345.00. Minimum amount due Rs.600 on card XX1234. Due date 05-01-27.", t))
        assertNull(EmailParser.parse("deals@amazon.in", "Great Indian Sale is live", "Shop now. Total savings up to ₹5,000 on Amazon.", t))
        assertNull(EmailParser.parse("noreply@bank.com", "OTP for login", "Your OTP is 123456 for account XX1234.", t))
        assertNull(EmailParser.parse("friend@gmail.com", "dinner", "I paid Rs 800 for dinner, send me your half", t))
        assertNull(EmailParser.parse("news@medium.com", "Daily digest", "10 stories about money and UPI you missed", t))
    }

    @Test fun gmailNotificationText() {
        // Gmail notification: title = sender name, big text = subject + snippet.
        val r = EmailParser.parse("HDFC Bank InstaAlerts", "You have done a UPI txn. Check details!",
            "You have done a UPI txn. Check details!\nDear Customer, Rs.499.00 has been debited from account **1234 to VPA swiggy@icici SWIGGY on 24-12-26.", t)!!
        assertEquals(49900L, r.amountPaise)
        assertEquals("email:hdfc bank instaalerts", r.sender)
    }

    @Test fun mboxReaderDecodesMime() {
        val mbox = """
            From 1234567890@xxx Tue Dec 24 10:15:30 +0000 2026
            From: =?UTF-8?B?SERGQyBCYW5r?= <alerts@hdfcbank.net>
            Subject: =?UTF-8?Q?You_have_done_a_UPI_txn?=
            Date: Tue, 24 Dec 2026 10:15:30 +0530 (IST)
            Content-Type: multipart/alternative; boundary="b1"

            --b1
            Content-Type: text/plain; charset=UTF-8
            Content-Transfer-Encoding: quoted-printable

            Rs.499.00 has been debited from account **1234 to VPA swiggy@icici on 24-=
            12-26. UPI Ref 436512345678
            --b1
            Content-Type: text/html; charset=UTF-8

            <p>ignored html</p>
            --b1--

            From 1234567891@xxx Tue Dec 24 11:00:00 +0000 2026
            From: Amazon.in <auto-confirm@amazon.in>
            Subject: Your Amazon.in order
            Date: 24 Dec 2026 11:00:00 +0000
            Content-Type: text/html; charset=UTF-8
            Content-Transfer-Encoding: base64

            ${java.util.Base64.getEncoder().encodeToString("<p>Thank you for your order.</p><p>Order #408-1</p><p>Order Total: &#8377;1,299.00</p>".toByteArray())}

            From 1234567892@xxx Tue Dec 24 12:00:00 +0000 2026
            From: news@medium.com
            Subject: Digest
            Content-Type: text/plain

            >From the editors: stories about money
        """.trimIndent()
        val emails = mutableListOf<Mbox.Email>()
        val n = Mbox.read(BufferedReader(StringReader(mbox))) { emails += it }
        assertEquals(3, n)
        assertEquals("HDFC Bank <alerts@hdfcbank.net>", emails[0].from)
        assertEquals("You have done a UPI txn", emails[0].subject)
        assertEquals(1_798_087_530_000L, emails[0].dateMs)          // 10:15:30 IST
        assertEquals(true, emails[0].body.contains("on 24-12-26"))
        assertEquals(true, emails[2].body.startsWith("From the editors"))

        val records = emails.mapNotNull { EmailParser.parse(it.from, it.subject, it.body, it.dateMs ?: 0) }
        assertEquals(2, records.size)
        assertEquals(49900L, records[0].amountPaise)
        assertEquals(Source.ORDER, records[1].source)
        assertEquals(129900L, records[1].amountPaise)
        assertNotNull(records[0].ref)
    }
}
