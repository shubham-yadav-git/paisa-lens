import XCTest
@testable import PaisaLens

/// Google Pay statement PDFs (shared fixtures in testdata/, fake names and ids; same as Android).
@MainActor
final class GooglePayStatementTests: XCTestCase {
    let zone = TimeZone(identifier: "Asia/Kolkata")!

    func fixture(_ name: String) throws -> String {
        let url = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent()
            .deletingLastPathComponent().appendingPathComponent("testdata/\(name)")
        return try String(contentsOf: url, encoding: .utf8)
    }

    func hour(_ ms: Int64) -> Int {
        var c = Calendar(identifier: .gregorian); c.timeZone = zone
        return c.component(.hour, from: Date(timeIntervalSince1970: Double(ms) / 1000))
    }

    func check(_ name: String) throws {
        let r = PdfStatementParser.parse(fileName: "gpay.pdf", text: try fixture(name), accountLast4: nil, zone: zone)
        XCTAssertEqual(r.records.count, 4, name); XCTAssertEqual(r.skippedRows, 0)
        let pay = r.records[0], recv = r.records[1], selfT = r.records[2], small = r.records[3]
        XCTAssertEqual(pay.amountPaise, 2_000_00); XCTAssertEqual(pay.direction, .DEBIT)
        XCTAssertEqual(pay.counterparty, "RAVI KUMAR"); XCTAssertEqual(pay.accountLast4, "1111"); XCTAssertEqual(pay.ref, "600000000001")
        XCTAssertEqual(hour(pay.timestamp), 20); XCTAssertEqual(pay.channel, .UPI)
        XCTAssertEqual(recv.direction, .CREDIT); XCTAssertEqual(recv.accountLast4, "2222"); XCTAssertEqual(recv.counterparty, "ASHA SINGH")
        XCTAssertEqual(selfT.direction, .DEBIT); XCTAssertEqual(selfT.accountLast4, "1111")
        XCTAssertTrue(selfT.counterparty!.hasPrefix("Self transfer to")); XCTAssertTrue(selfT.raw.contains("XX2222"))
        XCTAssertEqual(hour(selfT.timestamp), 0)
        XCTAssertEqual(small.amountPaise, 450_50)
        let sent = r.records.filter { $0.direction == .DEBIT && !$0.counterparty!.hasPrefix("Self") }.reduce(Int64(0)) { $0 + $1.amountPaise }
        let got = r.records.filter { $0.direction == .CREDIT }.reduce(Int64(0)) { $0 + $1.amountPaise }
        XCTAssertEqual(sent, 2_450_50); XCTAssertEqual(got, 5_000_00)
    }

    func testReadsAppOrder() throws { try check("gpay-statement.txt") }
    func testReadsLinesRegroupedByPosition() throws { try check("gpay-statement-regrouped.txt") }

    func testBothOrdersGiveTheSameRows() throws {
        let a = PdfStatementParser.parse(fileName: "gpay.pdf", text: try fixture("gpay-statement.txt"), accountLast4: nil, zone: zone).records
        let b = PdfStatementParser.parse(fileName: "gpay.pdf", text: try fixture("gpay-statement-regrouped.txt"), accountLast4: nil, zone: zone).records
        XCTAssertEqual(a.map(\.raw), b.map(\.raw))
        XCTAssertEqual(a.map(\.rawHash), b.map(\.rawHash))
    }

    func testMergesWithTheBankSmsOfTheSamePayment() throws {
        let repo = try Repository(store: nil, zone: zone)
        var c = Calendar(identifier: .gregorian); c.timeZone = zone
        let ts = Clock.ms(c.date(from: DateComponents(year: 2026, month: 6, day: 2, hour: 20, minute: 22))!)
        guard case .parsed(let sms) = SmsParser.parse(sender: "AD-SBIUPI", body: "Dear UPI user A/C X1111 debited by 2000.00 on date 02Jun26 trf to RAVI KUMAR Refno 600000000001. If not u? call 1800111109. -SBI", timestamp: ts) else { return XCTFail("sms") }
        _ = repo.ingestAll([sms])
        let out = repo.ingestAll(PdfStatementParser.parse(fileName: "gpay.pdf", text: try fixture("gpay-statement.txt"), accountLast4: nil, zone: zone).records)
        XCTAssertEqual(out[.MERGED], 1)
        XCTAssertEqual(repo.txns.count, 4)
    }
}
