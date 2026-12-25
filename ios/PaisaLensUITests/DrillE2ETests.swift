import XCTest

final class DrillE2ETests: XCTestCase {
    var report: [String] = []
    let app = XCUIApplication(bundleIdentifier: "com.shubhamy.paisalens")

    func probe(_ name: String) {
        let bar = app.navigationBars.firstMatch
        let count = app.staticTexts.matching(NSPredicate(format: "label MATCHES '[0-9]+ transactions?'")).firstMatch
        report.append("DRILL \(name.prefix(50)) | title=\(bar.exists ? bar.identifier : "-") count=\(count.exists ? count.label : "-") empty=\(app.staticTexts["No transactions match."].exists) state=\(app.state.rawValue)")
    }

    func back() { let b = app.navigationBars.firstMatch.buttons.firstMatch; if b.exists { b.tap(); sleep(1) } }

    override func tearDown() { try? report.joined(separator: "\n").write(toFile: "/Users/shubhamy/.claude/jobs/de7aacc0/tmp/drill.txt", atomically: true, encoding: .utf8) }

    func testDrillChipsAndInsights() throws {
        app.launchArguments = ["-PLDemo"]
        app.launch()
        XCTAssertTrue(app.scrollViews.firstMatch.waitForExistence(timeout: 15))
        // 1. Spending drill-down, then each breakdown chip, then a row inside the chip.
        app.buttons.matching(NSPredicate(format: "label BEGINSWITH 'Spent in'")).firstMatch.tap(); sleep(1)
        probe("Spent in")
        do {
            let t = app.navigationBars.firstMatch.identifier
            let r = app.collectionViews.firstMatch.buttons.matching(NSPredicate(format: "label CONTAINS '₹' AND NOT (label CONTAINS 'transaction')")).element(boundBy: 0)
            if r.exists { r.tap(); sleep(1); probe("  row in Spending"); if app.navigationBars.firstMatch.identifier != t { back() } }
        }
        let chipLabels = app.collectionViews.firstMatch.scrollViews.firstMatch.buttons.allElementsBoundByIndex.map(\.label)
        report.append("DRILL chips: \(chipLabels)")
        for l in chipLabels {
            let c = app.collectionViews.firstMatch.scrollViews.firstMatch.buttons[l].firstMatch
            guard c.exists else { report.append("DRILL chip gone \(l)"); continue }
            if !c.isHittable { app.collectionViews.firstMatch.scrollViews.firstMatch.swipeLeft() }
            c.tap(); sleep(1)
            probe("chip \(l)")
            let chipTitle = app.navigationBars.firstMatch.identifier
            let row = app.collectionViews.firstMatch.buttons.matching(NSPredicate(format: "label CONTAINS '₹' AND NOT (label CONTAINS 'transaction')")).element(boundBy: 0)
            report.append("DRILL cells: " + app.collectionViews.firstMatch.buttons.allElementsBoundByIndex.prefix(8).map { String($0.label.prefix(40)) }.joined(separator: " | "))
            if row.exists && row.isHittable {
                row.tap(); sleep(1); probe("  row in chip")
                XCTAssertNotEqual(app.navigationBars.firstMatch.identifier, chipTitle, "row inside chip \(l) opened nothing")
                back()
            }
            back()
        }
        back()
        // 2. Insights tab: every button.
        app.tabBars.buttons.element(boundBy: 2).tap(); sleep(2)
        report.append("DRILL tabs=\(app.tabBars.buttons.allElementsBoundByIndex.map(\.label))")
        var seen = Set<String>()
        for _ in 0..<8 {
            let root = app.collectionViews.firstMatch.exists ? app.collectionViews.firstMatch : app.scrollViews.firstMatch
            for l in root.buttons.allElementsBoundByIndex.filter({ $0.isHittable }).map(\.label) where !l.isEmpty && !seen.contains(l) {
                seen.insert(l)
                let b = root.buttons[l].firstMatch
                guard b.exists, b.isHittable else { continue }
                let navBefore = app.navigationBars.firstMatch.exists ? app.navigationBars.firstMatch.identifier : ""
                b.tap(); sleep(1)
                probe("ins \(l)")
                if app.state != .runningForeground { report.append("DRILL APP DIED"); app.launch(); break }
                if app.navigationBars.firstMatch.exists && app.navigationBars.firstMatch.identifier != navBefore { back() }
            }
            root.swipeUp(velocity: .slow)
        }
        try? report.joined(separator: "\n").write(toFile: "/Users/shubhamy/.claude/jobs/de7aacc0/tmp/drill.txt", atomically: true, encoding: .utf8)
    }
}
