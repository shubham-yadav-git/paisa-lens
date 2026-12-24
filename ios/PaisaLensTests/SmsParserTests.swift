import XCTest
@testable import PaisaLens

/// Port of SmsParserTest.kt. All samples are synthetic, modelled on common Indian bank alert formats.
final class SmsParserTests: XCTestCase {
    let t: Int64 = 1_766_000_000_000

    func parsed(_ sender: String, _ body: String, file: StaticString = #filePath, line: UInt = #line) -> ParsedRecord {
        let r = SmsParser.parse(sender: sender, body: body, timestamp: t)
        guard case .parsed(let rec) = r else {
            XCTFail("expected parsed for: \(body) but was \(r)", file: file, line: line)
            return ParsedRecord(source: .SMS, sender: "", timestamp: 0, amountPaise: 0, direction: .DEBIT, rawHash: "", raw: "")
        }
        return rec
    }

    func testHdfcUpiDebit() {
        let r = parsed("AD-HDFCBK", "Sent Rs.250.00 From HDFC Bank A/C *1234 To SWIGGY On 24/12/26 Ref 436512345678 Not You? Call 18002586161/SMS BLOCK UPI to 7308080808")
        XCTAssertEqual(r.amountPaise, 25000)
        XCTAssertEqual(r.direction, .DEBIT)
        XCTAssertEqual(r.ref, "436512345678")
        XCTAssertEqual(r.accountLast4, "1234")
        XCTAssertEqual(r.counterparty, "SWIGGY")
        XCTAssertEqual(r.channel, .UPI)
        XCTAssertEqual(r.kind, .PAYMENT)
    }

    func testHdfcUpiCreditFromVpa() {
        let r = parsed("VM-HDFCBK", "Credit Alert! Rs.5,000.00 credited to HDFC Bank A/c XX1234 on 24-12-26 from VPA rahul.k@okaxis (UPI 436512345679)")
        XCTAssertEqual(r.amountPaise, 500000)
        XCTAssertEqual(r.direction, .CREDIT)
        XCTAssertEqual(r.ref, "436512345679")
        XCTAssertEqual(r.counterparty, "rahul.k@okaxis")
    }

    func testSbiAmountWithoutCurrency() {
        let r = parsed("JD-SBIUPI-S", "Dear UPI user A/C X1234 debited by 120.0 on date 24Dec26 trf to ZOMATO Refno 436512345680. If not u? call 1800111109. -SBI")
        XCTAssertEqual(r.amountPaise, 12000)
        XCTAssertEqual(r.direction, .DEBIT)
        XCTAssertEqual(r.counterparty, "ZOMATO")
        XCTAssertEqual(r.ref, "436512345680")
        XCTAssertEqual(r.accountLast4, "1234")
    }

    func testIciciDebitFirstVerbWins() {
        let r = parsed("AX-ICICIT", "ICICI Bank Acct XX123 debited for Rs 450.00 on 24-Dec-26; AMAZON credited. UPI:436512345682. Call 18002662 for dispute.")
        XCTAssertEqual(r.direction, .DEBIT)
        XCTAssertEqual(r.amountPaise, 45000)
        XCTAssertEqual(r.counterparty, "AMAZON")
        XCTAssertEqual(r.ref, "436512345682")
        XCTAssertEqual(r.accountLast4, "123")
    }

    func testAxisP2mNarration() {
        let r = parsed("AD-AXISBK", "INR 999.00 debited A/c no. XX1234 24-12-26, 10:15:30 UPI/P2M/436512345683/NETFLIX Not you? SMS BLOCKUPI Cust ID to 919951860002 Axis Bank")
        XCTAssertEqual(r.ref, "436512345683")
        XCTAssertEqual(r.counterparty, "NETFLIX")
    }

    func testCardSpendIgnoresBalance() {
        let r = parsed("BZ-HDFCBK", "Spent Rs.2,000 On HDFC Bank Card 5678 At FLIPKART On 2026-12-24:10:15:00 Bal Rs.48,000")
        XCTAssertEqual(r.amountPaise, 200000)
        XCTAssertEqual(r.balancePaise, 4800000)
        XCTAssertEqual(r.accountLast4, "5678")
        XCTAssertEqual(r.channel, .CARD)
        XCTAssertEqual(r.counterparty, "FLIPKART")
    }

    func testBalanceFirstStillFindsTxnAmount() {
        let r = parsed("AD-KOTAKB", "Avl Bal Rs 10,000.00. Rs 300.00 debited from Kotak Bank a/c XX9876 to zepto@axl on 24-12-26 UPI Ref 436512345699")
        XCTAssertEqual(r.amountPaise, 30000)
        XCTAssertEqual(r.balancePaise, 1000000)
        XCTAssertEqual(r.counterparty, "zepto@axl")
    }

    func testReversalIsCredit() {
        let r = parsed("AD-HDFCBK", "Rs.300.00 credited to your A/c XX1234 towards reversal of UPI txn Ref 436512345690")
        XCTAssertEqual(r.kind, .REVERSAL)
        XCTAssertEqual(r.direction, .CREDIT)
        XCTAssertEqual(r.ref, "436512345690")
    }

    func testFailedPayment() {
        let r = parsed("AD-SBIUPI", "Your UPI transaction of Rs 300 to xyz@ybl from A/c X1234 has failed. Ref 436512345691")
        XCTAssertEqual(r.kind, .FAILED)
    }

    func testRefundToCard() {
        let r = parsed("AD-SBICRD", "Refund of Rs.499 from AMAZON credited to your SBI Credit Card ending 5678")
        XCTAssertEqual(r.kind, .REFUND)
        XCTAssertEqual(r.direction, .CREDIT)
    }

    func testCardBillPaymentReceived() {
        let r = parsed("AD-ICICIC", "Payment of Rs.15,000.00 has been received towards your ICICI Bank Credit Card XX5678. Thank you.")
        XCTAssertEqual(r.kind, .BILL_PAYMENT)
        XCTAssertEqual(r.direction, .CREDIT)
    }

    func testBillPaidViaCred() {
        let r = parsed("AD-HDFCBK", "Sent Rs.15000.00 From HDFC Bank A/C *1234 To CRED Club On 24/12/26 Ref 436512345692")
        XCTAssertEqual(r.kind, .BILL_PAYMENT)
        XCTAssertEqual(r.direction, .DEBIT)
    }

    func testAtmWithdrawal() {
        let r = parsed("AD-SBIINB", "Rs.2000 withdrawn from A/c XX1234 at SBI ATM S1AW000123 on 24Dec26. Avl Bal Rs.8000")
        XCTAssertEqual(r.kind, .CASH_WITHDRAWAL)
        XCTAssertEqual(r.amountPaise, 200000)
    }

    func testIndianGroupingLargeAmount() {
        let r = parsed("AD-HDFCBK", "Rs.1,23,456.50 credited to A/c XX1234 by NEFT from ACME PVT LTD on 24-12-26")
        XCTAssertEqual(r.amountPaise, 12345650)
        XCTAssertEqual(r.channel, .NETBANKING)
    }

    func testIgnoresOtpPromoRequestsAndReminders() {
        let ignored = [
            ("AD-HDFCBK", "123456 is your OTP for txn of Rs 500 at AMAZON. Do not share."),
            ("AD-HDFCBK", "Get a pre-approved loan of Rs 5,00,000 instantly! Apply now"),
            ("AD-PHONPE", "rahul@ybl has requested money Rs 200 from you on PhonePe"),
            ("AD-ICICIC", "Your credit card bill of Rs 12,000 is due on 30-12-26"),
            ("AD-HDFCBK", "Rs 999 will be debited from A/c XX1234 on 01-01-27 towards e-mandate NETFLIX"),
            ("AD-SBIINB", "Avl bal in A/c XX1234 is Rs 5,000.00 as on 24-12-26"),
        ]
        for (s, b) in ignored { XCTAssertEqual(SmsParser.parse(sender: s, body: b, timestamp: t), .ignored, b) }
    }

    func testNeverReadsPersonalSms() {
        XCTAssertEqual(SmsParser.parse(sender: "+919876543210", body: "Sent you Rs 500 for dinner, debited from my a/c", timestamp: t), .ignored)
        XCTAssertEqual(SmsParser.parse(sender: "9876543210", body: "Rs 500 credited", timestamp: t), .ignored)
    }

    func testRawHashStableAndDistinct() {
        let body = "Sent Rs.20.00 From HDFC Bank A/C *1234 To CHAI POINT On 24/12/26"
        let a = parsed("AD-HDFCBK", body)
        let b = SmsParser.parse(sender: "AD-HDFCBK", body: body, timestamp: t).record!
        let c = SmsParser.parse(sender: "AD-HDFCBK", body: body, timestamp: t + 60_000).record!
        XCTAssertEqual(a.rawHash, b.rawHash)
        XCTAssertNotEqual(a.rawHash, c.rawHash)
    }

    func testAmountFormatting() {
        XCTAssertEqual(Amounts.format(12345650), "₹1,23,456.50")
        XCTAssertEqual(Amounts.format(99900), "₹999")
        XCTAssertEqual(Amounts.format(5), "₹0.05")
        XCTAssertEqual(Amounts.toPaise("10.5"), 1050)
    }

    // MARK: iOS-specific: text that arrives without a business sender

    func testUnattributedNeedsBankEvidence() {
        // A friend's chat forwarded by a too-broad automation is refused.
        XCTAssertEqual(SmsParser.parseUnattributed(sender: nil, body: "I paid Rs 500 for dinner, send me your share", timestamp: t), .ignored)
        // A phone-number or contact-name sender is personal and never parsed.
        XCTAssertEqual(SmsParser.parseUnattributed(sender: "+91 98765 43210", body: "Rs.250 debited from A/c XX1234 UPI Ref 436512345678", timestamp: t), .ignored)
        XCTAssertEqual(SmsParser.parseUnattributed(sender: "Rahul Kumar", body: "Rs.250 debited from A/c XX1234 UPI Ref 436512345678", timestamp: t), .ignored)
        // A real alert with no sender is parsed.
        let r = SmsParser.parseUnattributed(sender: nil, body: "Sent Rs.250.00 From HDFC Bank A/C *1234 To SWIGGY On 24/12/26 Ref 436512345678", timestamp: t).record
        XCTAssertEqual(r?.amountPaise, 25000)
        XCTAssertEqual(r?.sender, SmsParser.UNKNOWN_SENDER)
        // A business sender from Shortcuts is used as-is.
        XCTAssertEqual(SmsParser.parseUnattributed(sender: "AD-HDFCBK", body: "Sent Rs.250.00 From HDFC Bank A/C *1234 To SWIGGY On 24/12/26", timestamp: t).record?.sender, "AD-HDFCBK")
        // OTPs are still dropped.
        XCTAssertEqual(SmsParser.parseUnattributed(sender: nil, body: "123456 is your OTP for txn of Rs 500 on card XX1234", timestamp: t), .ignored)
    }
}
