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

    /// A year of messages imports quickly, and the lookup indexes match a full scan after
    /// ingest, merge, delete, undo and restore.
    func testBulkIngestFastAndIndexesConsistent() throws {
        let repo = try Repository(store: nil)
        let now = Clock.nowMs()
        let day: Int64 = 86_400_000
        let names = ["SWIGGY", "ZOMATO", "AMAZON", "BLINKIT", "UBER", "NETFLIX", "JIO", "DMART"]
        var recs: [ParsedRecord] = []
        var ref = 436_500_000_000
        for i in 0..<3000 {
            ref += 13
            let ts = now - Int64(i) * day * 365 / 3000
            let body = "Sent Rs.\(100 + (i * 37) % 4000).00 From HDFC Bank A/C *1234 To \(names[i % names.count]) On 24/12/26 Ref \(ref)"
            recs.append(SmsParser.parse(sender: "AD-HDFCBK", body: body, timestamp: ts).record!)
        }
        let start = Date()
        let out = repo.ingestAll(recs)
        let ms = Date().timeIntervalSince(start) * 1000
        XCTAssertEqual(out[.ADDED], 3000)
        XCTAssertLessThan(ms, 600, "3,000 messages took \(Int(ms)) ms")
        XCTAssertTrue(repo.indexesConsistent())

        // Same messages again: all duplicates. Pasted copies merge or dedupe.
        XCTAssertEqual(repo.ingestAll(Array(recs.prefix(200)))[.DUPLICATE], 200)
        XCTAssertTrue(repo.indexesConsistent())

        let ids = repo.allTxns.prefix(50).map(\.id)
        let undo = repo.deleteTxns(ids)
        XCTAssertEqual(repo.views.count, 2950)
        XCTAssertTrue(repo.indexesConsistent())
        if let u = undo { XCTAssertTrue(repo.undoDelete(u)) }
        XCTAssertEqual(repo.views.count, 3000)
        XCTAssertTrue(repo.indexesConsistent())

        let snap = repo.snapshot
        try repo.replaceAll(with: snap)
        XCTAssertEqual(repo.views.count, 3000)
        XCTAssertTrue(repo.indexesConsistent())
        XCTAssertEqual(repo.ingestAll(Array(recs.suffix(100)))[.DUPLICATE], 100)
        try repo.wipe()
        XCTAssertTrue(repo.indexesConsistent())
        XCTAssertEqual(repo.ingest(recs[0]), .ADDED)
    }
}
