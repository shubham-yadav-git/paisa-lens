import XCTest
@testable import PaisaLens

/// The derived-data cache: reused between redraws, dropped as soon as the data changes.
@MainActor
final class DerivedCacheTests: XCTestCase {
    func sms(_ body: String, _ ts: Int64) -> ParsedRecord {
        SmsParser.parse(sender: "AD-HDFCBK", body: body, timestamp: ts).record!
    }

    func testCacheReusedUntilDataChanges() throws {
        let repo = try Repository(store: nil)
        let now = Clock.nowMs()
        _ = repo.ingest(sms("Sent Rs.250.00 From HDFC Bank A/C *1234 To SWIGGY On 24/12/26 Ref 436512345678", now - 3_600_000))
        var calls = 0
        let a = repo.cached("probe") { calls += 1; return repo.views.count }
        let b = repo.cached("probe") { calls += 1; return repo.views.count }
        XCTAssertEqual(a, 1); XCTAssertEqual(b, 1); XCTAssertEqual(calls, 1)
        XCTAssertEqual(repo.views.count, 1)

        _ = repo.ingest(sms("Sent Rs.300.00 From HDFC Bank A/C *1234 To ZOMATO On 24/12/26 Ref 436512345690", now - 1_800_000))
        XCTAssertEqual(repo.views.count, 2, "views must refresh after an ingest")
        XCTAssertEqual(repo.allTxns.count, 2)
        let c = repo.cached("probe") { calls += 1; return repo.views.count }
        XCTAssertEqual(c, 2); XCTAssertEqual(calls, 2)

        repo.deleteTxns([repo.allTxns[0].id])
        XCTAssertEqual(repo.views.count, 1, "views must refresh after a delete")
    }

    func testDifferentKeysAreSeparate() throws {
        let repo = try Repository(store: nil)
        let x = repo.cached("k", 1) { "one" }
        let y = repo.cached("k", 2) { "two" }
        XCTAssertEqual(x, "one"); XCTAssertEqual(y, "two")
        XCTAssertEqual(repo.cached("k", 2) { "changed" }, "two")
    }
}
