import XCTest
@testable import PaisaLens

/// Emails from the "Log email" Shortcut: bank alerts, order confirmations, and the much larger
/// pile of mail that must be dropped without saving anything.
@MainActor
final class EmailParserTests: XCTestCase {
    let t: Int64 = 1_766_570_400_000

    let hdfcAlert = """
    Dear Customer,

    Rs.499.00 has been debited from account **1234 to VPA swiggy@icici SWIGGY on 24-12-26. Your UPI transaction reference number is 436512345678.

    If you did not authorize this transaction, please report it immediately by calling 18002586161 or SMS BLOCK UPI to 7308080808.

    Warm Regards,
    HDFC Bank

    Never share your OTP, PIN or password with anyone. HDFC Bank never asks for these details. This is a system-generated email, please do not reply.
    """

    let creditHtml = """
    <html><head><style>p{color:#333}</style></head><body><p>Dear Customer,</p>
    <p>Your A/c XX5678 is credited with INR 85,000.00 on 01-12-26 by NEFT from ACME PVT LTD. Avl Bal: INR 1,02,345.00</p>
    <p>Get exciting offers on our credit cards. <a href="#">Click here</a></p></body></html>
    """

    let amazonOrder = """
    Hello Shubham,
    Thank you for your order. We'll send a confirmation when your item ships.
    Order #408-1234567-1234567
    boAt Rockerz 450 Bluetooth Headphones
    Quantity: 1
    Order Total: ₹1,299.00
    """

    func testBankAlertEmailWithSafetyFooter() {
        let r = EmailParser.parse(sender: "HDFC Bank InstaAlerts <alerts@hdfcbank.net>", subject: "You have done a UPI txn. Check details!", body: hdfcAlert, timestamp: t)!
        XCTAssertEqual(r.amountPaise, 49900)
        XCTAssertEqual(r.direction, .DEBIT)
        XCTAssertEqual(r.source, .NOTIFICATION)
        XCTAssertEqual(r.sender, "email:hdfcbank.net")
        XCTAssertEqual(r.ref, "436512345678")
    }

    func testHtmlCreditEmailWithPromoLine() {
        let r = EmailParser.parse(sender: "alerts@icicibank.com", subject: "Transaction alert", body: creditHtml, timestamp: t)!
        XCTAssertEqual(r.amountPaise, 8_500_000)
        XCTAssertEqual(r.direction, .CREDIT)
        XCTAssertEqual(r.accountLast4, "5678")
    }

    func testOrderConfirmation() {
        let r = EmailParser.parse(sender: "auto-confirm@amazon.in", subject: "Your Amazon.in order #408-1234567-1234567", body: amazonOrder, timestamp: t)!
        XCTAssertEqual(r.source, .ORDER)
        XCTAssertEqual(r.amountPaise, 129900)
        XCTAssertEqual(r.counterparty, "Amazon")
    }

    func testShippedMailOfSameOrderIsSameRecord() {
        let a = EmailParser.parse(sender: "auto-confirm@amazon.in", subject: "Your Amazon.in order", body: amazonOrder, timestamp: t)!
        let shipped = amazonOrder.replacingOccurrences(of: "Thank you for your order. We'll send a confirmation when your item ships.", with: "Your order has shipped and will arrive Friday.")
        let b = EmailParser.parse(sender: "shipment-tracking@amazon.in", subject: "Shipped: boAt Rockerz", body: shipped, timestamp: t + 86_400_000)!
        XCTAssertEqual(a.rawHash, b.rawHash)
    }

    func testDropsNonTransactionMail() {
        // Promotions, statements, newsletters, OTPs, personal mail.
        XCTAssertNil(EmailParser.parse(sender: "offers@hdfcbank.net", subject: "Exclusive offer: Rs.500 cashback on UPI", body: "Pay Rs.100 via UPI and get cashback up to Rs.500 on your account. Click here.", timestamp: t))
        XCTAssertNil(EmailParser.parse(sender: "estatement@icicibank.com", subject: "Your credit card statement", body: "Total amount due Rs.12,345.00. Minimum amount due Rs.600 on card XX1234. Due date 05-01-27.", timestamp: t))
        XCTAssertNil(EmailParser.parse(sender: "deals@amazon.in", subject: "Great Indian Sale is live", body: "Shop now. Total savings up to ₹5,000 on Amazon.", timestamp: t))
        XCTAssertNil(EmailParser.parse(sender: "noreply@bank.com", subject: "OTP for login", body: "Your OTP is 123456 for account XX1234.", timestamp: t))
        XCTAssertNil(EmailParser.parse(sender: "friend@gmail.com", subject: "dinner", body: "I paid Rs 800 for dinner, send me your half", timestamp: t))
        XCTAssertNil(EmailParser.parse(sender: "news@medium.com", subject: "Daily digest", body: "10 stories about money and UPI you missed", timestamp: t))
    }

    func testEmailAlertMergesWithSameSms() throws {
        let repo = try Repository(store: nil)
        let sms = SmsParser.parse(sender: "AD-HDFCBK", body: "Rs.499.00 debited from A/c **1234 to VPA swiggy@icici on 24-12-26. UPI Ref 436512345678", timestamp: t).record!
        XCTAssertEqual(repo.ingest(sms), .ADDED)
        let email = EmailParser.parse(sender: "alerts@hdfcbank.net", subject: "UPI txn", body: hdfcAlert, timestamp: t + 120_000)!
        XCTAssertNotEqual(repo.ingest(email), .ADDED)
        XCTAssertEqual(repo.txns.count, 1)
    }

    func testSpooledEmailDrainsAndUnknownIsDropped() throws {
        let repo = try Repository(store: nil)
        let good = Spool.Item(sender: "alerts@hdfcbank.net", text: hdfcAlert, timestamp: t, subject: "UPI txn", isEmail: true)
        guard case .added = MessageIngest.logLive(good, into: repo) else { return XCTFail("email not added") }
        let junk = Spool.Item(sender: "news@medium.com", text: "Rs 500 bank account tips", timestamp: t, subject: "Digest", isEmail: true)
        XCTAssertEqual(MessageIngest.logLive(junk, into: repo), .ignored)
        XCTAssertEqual(repo.unparsed.count, 0)
    }

    func testOldSpoolFilesStillDecode() throws {
        let old = #"{"sender":"AD-HDFCBK","text":"hi","timestamp":1}"#.data(using: .utf8)!
        let item = try JSONDecoder().decode(Spool.Item.self, from: old)
        XCTAssertNil(item.isEmail)
    }
}

/// Port of the Android mbox test: MIME, encoded words, base64, quoted-printable, mboxrd escapes.
final class MboxTests: XCTestCase {
    func testReaderDecodesMime() {
        let html = Data("<p>Thank you for your order.</p><p>Order #408-1</p><p>Order Total: &#8377;1,299.00</p>".utf8).base64EncodedString()
        let mbox = """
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

        \(html)

        From 1234567892@xxx Tue Dec 24 12:00:00 +0000 2026
        From: news@medium.com
        Subject: Digest
        Content-Type: text/plain

        >From the editors: stories about money
        """
        var emails: [Mbox.Email] = []
        let n = Mbox.read(lines: AnySequence(mbox.components(separatedBy: "\n"))) { emails.append($0) }
        XCTAssertEqual(n, 3)
        XCTAssertEqual(emails[0].from, "HDFC Bank <alerts@hdfcbank.net>")
        XCTAssertEqual(emails[0].subject, "You have done a UPI txn")
        XCTAssertEqual(emails[0].dateMs, 1_798_087_530_000)
        XCTAssertTrue(emails[0].body.contains("on 24-12-26"))
        XCTAssertTrue(emails[2].body.hasPrefix("From the editors"))

        let records = emails.compactMap { EmailParser.parse(sender: $0.from, subject: $0.subject, body: $0.body, timestamp: $0.dateMs ?? 0) }
        XCTAssertEqual(records.count, 2)
        XCTAssertEqual(records[0].amountPaise, 49900)
        XCTAssertEqual(records[1].source, .ORDER)
        XCTAssertEqual(records[1].amountPaise, 129900)
    }

    func testStreamsFromFile() throws {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent("t-\(UUID().uuidString).mbox")
        try "From a\r\nFrom: x@hdfcbank.net\r\nSubject: s\r\n\r\nbody one\r\nFrom b\r\nFrom: y@z.com\r\n\r\nbody two".write(to: url, atomically: true, encoding: .utf8)
        defer { try? FileManager.default.removeItem(at: url) }
        var bodies: [String] = []
        XCTAssertEqual(try Mbox.read(fileURL: url) { bodies.append($0.body) }, 2)
        XCTAssertEqual(bodies.map { $0.trimmed }, ["body one", "body two"])
    }
}
