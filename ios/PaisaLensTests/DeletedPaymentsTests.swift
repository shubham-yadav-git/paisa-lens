import XCTest
@testable import PaisaLens

/// A deleted payment stays deleted when a copy arrives from another source.
@MainActor
final class DeletedPaymentsTests: XCTestCase {
    let zone = TimeZone(identifier: "Asia/Kolkata")!
    let t0: Int64 = 1_766_550_000_000   // 24 Dec 2025, 09:50 IST
    let netflix = "Sent Rs.649.00 From HDFC Bank A/C *1234 To NETFLIX On 24/12/25 Ref 436512340007"

    func repo() throws -> Repository { try Repository(store: nil, zone: zone) }
    func sms(_ body: String, _ ts: Int64) -> ParsedRecord { SmsParser.parse(sender: "AD-HDFCBK", body: body, timestamp: ts).record! }
    func statement(_ csv: String) -> [ParsedRecord] { StatementImporter.import(fileName: "dec.csv", content: csv, accountLast4: "1234", zone: zone).records }

    func testStatementRowOfDeletedSmsPaymentIsSkipped() throws {
        let r = try repo()
        _ = r.ingest(sms(netflix, t0))
        _ = r.deleteTxns(r.allTxns.map(\.id))
        let out = r.ingestAll(statement("Date,Narration,Withdrawal,Deposit\n24/12/2025,UPI-NETFLIX-436512340007,649.00,\n24/12/2025,UPI-ZEPTO-436512345000,99.00,\n"))
        XCTAssertEqual(out[.DUPLICATE], 1)
        XCTAssertEqual(out[.ADDED], 1)
        XCTAssertEqual(r.allTxns.map(\.amountPaise), [99_00])
    }

    func testRowWithoutReferenceMatchesSameDayOnly() throws {
        let r = try repo()
        _ = r.ingest(sms(netflix, t0))
        _ = r.deleteTxns(r.allTxns.map(\.id))
        let out = r.ingestAll(statement("Date,Narration,Withdrawal,Deposit\n24/12/2025,POS NETFLIX COM,649.00,\n27/12/2025,POS NETFLIX COM,649.00,\n"))
        XCTAssertEqual(out[.DUPLICATE], 1, "same day: the deleted payment")
        XCTAssertEqual(out[.ADDED], 1, "three days later: a different payment")
    }

    func testUndoForgetsTheDeletedPayment() throws {
        let r = try repo()
        _ = r.ingest(sms(netflix, t0))
        let d = r.deleteTxns(r.allTxns.map(\.id))!
        XCTAssertTrue(r.deletedHashes.keys.contains { $0.hasPrefix(DeletedPayments.prefix) })
        XCTAssertTrue(r.undoDelete(d))
        XCTAssertFalse(r.deletedHashes.keys.contains { $0.hasPrefix(DeletedPayments.prefix) })
        XCTAssertEqual(r.ingestAll(statement("Date,Narration,Withdrawal,Deposit\n24/12/2025,UPI-NETFLIX-436512340007,649.00,\n"))[.MERGED], 1)
    }

    /// Same text as Android's DeletedPayments for the same payment, so backups move between phones.
    func testKeyFormatMatchesAndroidAndRoundTrips() {
        let rec = ParsedRecord(source: .SMS, sender: "AD-HDFCBK", timestamp: t0, amountPaise: 649_00, direction: .DEBIT,
                               ref: "436512340007", accountLast4: "1234", counterparty: "Café", rawHash: "h", raw: "x")
        let key = DeletedPayments.encode(amountPaise: 649_00, direction: .DEBIT, kind: .PAYMENT, timestamp: t0, records: [rec])!
        XCTAssertEqual(key, "pay~1|64900|DEBIT|PAYMENT|1766550000000|SMS,1766550000000,436512340007,1234,436166c3a9,1")
        let c = DeletedPayments.decode(key, ghostId: -1)!
        XCTAssertEqual(c.records.first?.counterparty, "Café")
        XCTAssertEqual(c.records.first?.ref, "436512340007")
        XCTAssertNil(DeletedPayments.decode("sms~abc", ghostId: -1))
        var manual = rec; manual.source = .MANUAL
        XCTAssertNil(DeletedPayments.encode(amountPaise: 1, direction: .DEBIT, kind: .PAYMENT, timestamp: t0, records: [manual]))
    }
}
