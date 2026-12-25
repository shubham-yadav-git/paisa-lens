import XCTest
@testable import PaisaLens

/// The same payments in a UPI app's statement and in the bank's statement are counted once.
@MainActor
final class CrossStatementDuplicateTests: XCTestCase {
    let zone = TimeZone(identifier: "Asia/Kolkata")!
    let phonepe = """
    Transaction Statement for 98XXXXXX10
    Dec 01, 2026  Paid to Swiggy  DEBIT  ₹450
    09:15 pm  Transaction ID T2612012115123456789
    UTR No. 436512345000
    Paid by XXXXXXXX1234
    Dec 03, 2026  Paid to Ramesh Kumar  DEBIT  ₹2,000
    10:02 am  Transaction ID T2612031002123456789
    UTR No. 436598765432
    Paid by XXXXXXXX1234
    """
    let bankWithRefs = "Date  Narration  Chq./Ref.No.  Value Dt  Withdrawal Amt.  Deposit Amt.  Closing Balance\nOpening Balance 10,000.00\n" +
        "01/12/26  UPI-SWIGGY-SWIGGY@YBL-YESB0YBLUPI-436512345000-PAYMENT  0000436512345000  01/12/26  450.00  9,550.00\n" +
        "03/12/26  UPI-RAMESH KUMAR-RAMESH@OKSBI-SBIN0001234-436598765432-UPI  0000436598765432  03/12/26  2,000.00  7,550.00"
    let bankNoRefs = "Date  Narration  Withdrawal  Deposit  Balance\nOpening Balance 10,000.00\n" +
        "01/12/2026  UPI/SWIGGY  450.00  9,550.00\n03/12/2026  UPI/RAMESH KUMAR  2,000.00  7,550.00\n" +
        "03/12/2026  UPI/RAMESH KUMAR  2,000.00  5,550.00"

    func pdf(_ name: String, _ text: String, _ acct: String?) -> [ParsedRecord] {
        PdfStatementParser.parse(fileName: name, text: text, accountLast4: acct, zone: zone).records
    }

    func testWithReferenceNumbersTheyMerge() throws {
        let r = try Repository(store: nil, zone: zone)
        _ = r.ingestAll(pdf("phonepe.pdf", phonepe, nil))
        let out = r.ingestAll(pdf("hdfc.pdf", bankWithRefs, "1234"))
        XCTAssertEqual(out[.MERGED], 2); XCTAssertEqual(r.txns.count, 2)
    }

    func testWithoutReferenceNumbersTheyStillMergeByDayAmountAndName() throws {
        let r = try Repository(store: nil, zone: zone)
        _ = r.ingestAll(pdf("phonepe.pdf", phonepe, nil))
        let out = r.ingestAll(pdf("hdfc.pdf", bankNoRefs, "1234"))
        XCTAssertEqual(out[.MERGED], 2)
        XCTAssertEqual(out[.ADDED], 1, "the bank's second ₹2,000 that day has no PhonePe copy")
        XCTAssertEqual(r.txns.count, 3)
    }

    func testTwoSamePaymentsOnOneStatementStayTwoPayments() throws {
        let r = try Repository(store: nil, zone: zone)
        let csv = "Date,Narration,Withdrawal,Deposit,Balance\n24/12/2026,UPI/CHAI POINT,20.00,,980.00\n24/12/2026,UPI/CHAI POINT,20.00,,960.00\n"
        _ = r.ingestAll(StatementImporter.import(fileName: "a.csv", content: csv, accountLast4: "1234", zone: zone).records)
        XCTAssertEqual(r.txns.count, 2)
    }

    func testReimportUnderAnotherNameWithoutAccountDoesNotDuplicate() throws {
        let r = try Repository(store: nil, zone: zone)
        _ = r.ingestAll(pdf("dec.pdf", bankNoRefs, "1234"))
        let out = r.ingestAll(pdf("dec (1).pdf", bankNoRefs, nil))
        XCTAssertEqual(r.txns.count, 3)
        XCTAssertEqual(out[.ADDED] ?? 0, 0)
    }
}
