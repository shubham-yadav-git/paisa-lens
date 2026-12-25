import XCTest
@testable import PaisaLens

/// Port of PatternsTest.kt: six synthetic months with a known shape (salary, rent, daily chai,
/// growing shopping, weekend food). Same data, same expected numbers.
final class PatternsTests: XCTestCase {
    let zone = TimeZone(identifier: "Asia/Kolkata")!
    let end = YearMonth(2026, 12)
    var nextId: Int64 = 0

    private var cal: Calendar { var c = Calendar(identifier: .gregorian); c.timeZone = zone; return c }

    private func ms(_ m: YearMonth, _ day: Int, _ hour: Int) -> Int64 {
        Clock.ms(cal.date(from: DateComponents(year: m.year, month: m.month, day: day, hour: hour))!)
    }

    private func t(_ m: YearMonth, _ day: Int, _ hour: Int, _ paise: Int64, _ cat: PaisaLens.Category, _ merchant: String, _ dir: Direction = .DEBIT) -> TxnView {
        nextId += 1
        return TxnView(id: nextId, amountPaise: paise, direction: dir, kind: .PAYMENT, category: cat, merchant: merchant, timestamp: ms(m, day, hour))
    }

    private func data() -> [TxnView] {
        var out: [TxnView] = []
        for i in 0..<6 {
            let m = end.minus(5 - i)
            out.append(t(m, 1, 10, 80_000_00, .INCOME, "ACME PVT LTD", .CREDIT))
            out.append(t(m, 2, 9, 20_000_00, .RENT, "Landlord"))
            for d in 3...22 { out.append(t(m, d, 17, 20_00, .FOOD, "Chai Point")) }        // 20 small payments
            out.append(t(m, 5, 20, Int64(2_000_00 + i * 1_500_00), .SHOPPING, "Amazon"))     // shopping grows
            // Weekend dinners: first Saturday of the month at 21:00.
            let sat = (1...7).first { Insights(zone: zone).weekday(ms(m, $0, 12)) == .SAT }!
            out.append(t(m, sat, 21, 3_000_00, .FOOD, "Swiggy"))
        }
        return out
    }

    private var patterns: Patterns { Patterns(zone: zone) }

    func testAveragesSavingsAndMonths() {
        let o = patterns.overview(data(), end: end, months: 6, endIsPartial: false)
        XCTAssertEqual(o.monthsCovered, 6)
        XCTAssertEqual(o.from, YearMonth(2026, 7))
        XCTAssertEqual(o.avgMonthlyIncomePaise, 80_000_00)
        // Per month: rent 20,000 + chai 400 + dinner 3,000 + shopping (2,000..9,500, avg 5,750) = 29,150.
        XCTAssertEqual(o.avgMonthlySpendPaise, 29_150_00)
        XCTAssertEqual(o.savingsRatePct, 63)
        XCTAssertEqual(o.highestMonth?.0, YearMonth(2026, 12))
        XCTAssertEqual(o.lowestMonth?.0, YearMonth(2026, 7))
    }

    func testCategoriesMerchantsAndTrend() {
        let o = patterns.overview(data(), end: end, months: 6, endIsPartial: false)
        XCTAssertEqual(o.categories.first?.category, .RENT)
        let shopping = o.categories.first { $0.category == .SHOPPING }!
        XCTAssertGreaterThan(shopping.changePct!, 50, "shopping should be rising: \(String(describing: shopping.changePct))")
        XCTAssertEqual(o.categories.first { $0.category == .RENT }?.changePct, 0)
        XCTAssertEqual(o.merchants.first?.merchant, "Landlord")
        XCTAssertEqual(o.merchants.first { $0.merchant == "Chai Point" }?.count, 120)
    }

    func testHabits() {
        let o = patterns.overview(data(), end: end, months: 6, endIsPartial: false)
        XCTAssertEqual(o.smallCount, 120)
        XCTAssertEqual(o.smallPerMonthPaise, 400_00)
        XCTAssertEqual(o.peakHour, 17)         // the daily 5 pm chai, not the one big rent transfer
        XCTAssertTrue(o.highlights.contains { $0.title.contains("Shopping rising") })
        XCTAssertTrue(o.highlights.contains { $0.title.hasPrefix("You keep 63%") })
    }

    func testRunningMonthIsLeftOutOfAverages() {
        // December has only salary + rent so far: it must not pull the averages down.
        let cutoff = ms(YearMonth(2026, 12), 3, 0)
        let partial = data().filter { !($0.timestamp >= cutoff) }
        let o = patterns.overview(partial, end: end, months: 6, endIsPartial: true)
        XCTAssertEqual(o.monthly.count, 6)
        // Jul..Nov: rent 20,000 + chai 400 + dinner 3,000 + shopping avg (2,000..8,000 = 5,000) = 28,400.
        XCTAssertEqual(o.avgMonthlySpendPaise, 28_400_00)
        XCTAssertEqual(o.lowestMonth?.0, YearMonth(2026, 7))
    }

    func testShortWindowAndEmpty() {
        let three = patterns.overview(data(), end: end, months: 3, endIsPartial: false)
        XCTAssertEqual(three.monthsCovered, 3)
        XCTAssertNil(three.categories.first?.changePct)   // too short to compare
        let empty = patterns.overview([], end: end, months: nil)
        XCTAssertTrue(empty.isEmpty)
        XCTAssertTrue(empty.highlights.isEmpty)
        // "All" starts at the first transaction, not years earlier.
        XCTAssertEqual(patterns.overview(data(), end: end, months: nil, endIsPartial: false).monthsCovered, 6)
    }
}
