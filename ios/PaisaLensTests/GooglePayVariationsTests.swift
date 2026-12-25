import XCTest
@testable import PaisaLens

/// testdata/gpay/: one statement per variation, with the rows expected of both apps.
@MainActor
final class GooglePayVariationsTests: XCTestCase {
    let zone = TimeZone(identifier: "Asia/Kolkata")!
    let testdata = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent()
        .deletingLastPathComponent().appendingPathComponent("testdata")

    func read(_ path: String) throws -> String { try String(contentsOf: testdata.appendingPathComponent(path), encoding: .utf8) }
    func json(_ path: String) throws -> [String: Any] {
        try XCTUnwrap(JSONSerialization.jsonObject(with: Data(try read(path).utf8)) as? [String: Any])
    }
    func cases() throws -> [(String, [String: Any])] {
        let c = try XCTUnwrap(json("gpay/expected.json")["cases"] as? [String: [String: Any]])
        return c.sorted { $0.key < $1.key }.map { ($0.key, $0.value) }
    }
    func parse(_ text: String) -> StatementImporter.Report {
        PdfStatementParser.parse(fileName: "gpay.pdf", text: text, accountLast4: nil, zone: zone)
    }
    func fixture(_ name: String) throws -> StatementImporter.Report { parse(try read("gpay/\(name).txt")) }

    func when(_ ms: Int64) -> String {
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US_POSIX"); f.timeZone = zone; f.dateFormat = "yyyy-MM-dd HH:mm"
        return f.string(from: Date(timeIntervalSince1970: Double(ms) / 1000))
    }

    func testEveryVariationReadsAsExpected() throws {
        let all = try cases()
        XCTAssertGreaterThanOrEqual(all.count, 20)
        for (name, c) in all {
            let r = try fixture(name)
            let reader = c["reader"] as! String
            func long(_ k: String) -> Int64? { (c[k] as? NSNumber)?.int64Value }
            XCTAssertEqual(r.reader, reader, name)
            XCTAssertEqual(r.skippedRows, c["skipped"] as! Int, "\(name) skipped")
            XCTAssertEqual(r.skippedStatus, c["skippedStatus"] as! Int, "\(name) status")
            XCTAssertEqual(r.expectedSentPaise, long("expectedSent"), "\(name) sent")
            XCTAssertEqual(r.expectedReceivedPaise, long("expectedReceived"), "\(name) received")
            XCTAssertEqual(r.sumMismatch, c["mismatch"] as! Bool, "\(name) mismatch")
            XCTAssertEqual(r.notEnglish, c["notEnglish"] as! Bool, "\(name) language")
            let rows = c["rows"] as! [[String: Any]]
            XCTAssertEqual(r.records.count, rows.count, "\(name) rows \(r.records.map(\.raw)) \(r.skippedLines)")
            if r.records.count != rows.count { continue }
            for (i, (w, g)) in zip(rows, r.records).enumerated() {
                let at = "\(name) row \(i)"
                let time = w["when"] as! String
                XCTAssertEqual(when(g.timestamp), time.count == 10 ? "\(time) 12:00" : time, at)
                XCTAssertEqual(g.amountPaise, (w["amountPaise"] as! NSNumber).int64Value, at)
                XCTAssertEqual(g.direction.rawValue, w["direction"] as! String, at)
                XCTAssertFalse(g.timeKnown, at)
                if reader != "bank" {
                    XCTAssertEqual(g.counterparty, w["counterparty"] as? String, at)
                    XCTAssertEqual(g.accountLast4, w["accountLast4"] as? String, at)
                    XCTAssertEqual(g.ref, w["ref"] as? String, at)
                    XCTAssertEqual(g.kind.rawValue, w["kind"] as! String, at)
                }
                if let raw = w["raw"] as? String { XCTAssertEqual(g.raw, raw, at) }
                if let hash = w["rawHash"] as? String { XCTAssertEqual(g.rawHash, hash, at) }
            }
        }
    }

    func testRowsImportedBeforeKeepTheirHash() throws {
        let pinned = try XCTUnwrap(json("gpay/expected.json")["pinned"] as? [[String: String]])
        for name in ["gpay-statement.txt", "gpay-statement-regrouped.txt"] {
            let r = parse(try read(name))
            XCTAssertEqual(r.records.map(\.raw), pinned.map { $0["raw"]! }, name)
            XCTAssertEqual(r.expectedSentPaise, 2_450_50, name)
            XCTAssertEqual(r.expectedReceivedPaise, 5_000_00, name)
            XCTAssertFalse(r.sumMismatch, name)
            XCTAssertEqual(r.records.map(\.rawHash), pinned.map { $0["rawHash"]! }, name)
        }
    }

    // MARK: the same statement, mangled

    func same(_ label: String, _ want: StatementImporter.Report, _ got: StatementImporter.Report) {
        func rows(_ r: StatementImporter.Report) -> [String] {
            r.records.map { "\($0.raw)|\($0.rawHash)|\($0.counterparty ?? "")|\($0.accountLast4 ?? "")|\($0.ref ?? "")|\($0.kind)|\($0.channel)" }
        }
        XCTAssertEqual(rows(got), rows(want), label)
        XCTAssertEqual(got.skippedRows, want.skippedRows, label)
        XCTAssertEqual(got.skippedStatus, want.skippedStatus, label)
        XCTAssertEqual(got.expectedSentPaise, want.expectedSentPaise, label)
        XCTAssertEqual(got.expectedReceivedPaise, want.expectedReceivedPaise, label)
    }

    func gpayNames() throws -> [String] { try cases().filter { $0.1["reader"] as? String == "gpay" }.map(\.0) }

    func testOddSpacesAndInvisibleCharactersChangeNothing() throws {
        var seed = 7
        func next(_ n: Int) -> Int { seed = (seed * 1103515245 + 12345) % 2147483648; return (seed >> 16) % n }
        let spaces = [" ", "  ", "\t", "\u{A0}", "\u{202F}", " \u{200B}", " \u{A0} "]
        let invisible = ["\u{200B}", "\u{200D}", "\u{AD}", "\u{FEFF}", "\u{2060}"]
        for name in try gpayNames() {
            let text = try read("gpay/\(name).txt")
            for n in 0..<5 {
                var mangled = ""
                for ch in text.unicodeScalars {
                    if ch == " " { mangled += spaces[next(spaces.count)] } else { mangled.unicodeScalars.append(ch) }
                    if ch != "\n" && next(12) == 0 { mangled += invisible[next(invisible.count)] }
                    if ch == "\n" && next(6) == 0 { mangled += " \u{A0}\n" }
                }
                if next(2) == 0 { mangled = mangled.replacingOccurrences(of: "\n", with: "\r\n") }
                same("\(name) #\(n)", parse(text), parse(mangled))
            }
        }
    }

    func testAPageBreakAnywhereChangesNothing() throws {
        let furniture = ["Page 1 of 2", "Transaction statement", "9000000000, someone@example.com", "Date & time Transaction details Amount"]
        let row = Rx("^(?:[0-9]{1,2}:[0-9]{2}.*)?[0-9]{2} ?[A-Z][a-z]{2},? ?[0-9]{4}(?! ?-)")
        var tried = 0
        for name in try gpayNames() {
            let lines = try read("gpay/\(name).txt").components(separatedBy: "\n")
            guard let first = lines.firstIndex(where: { row.contains($0) }) else { continue }
            let want = parse(lines.joined(separator: "\n"))
            for i in (first + 1)..<lines.count {
                same("\(name) @\(i)", want, parse((lines[..<i] + furniture + lines[i...]).joined(separator: "\n")))
                tried += 1
            }
        }
        XCTAssertGreaterThan(tried, 300)
    }

    func testNeverReadsABankStatement() throws {
        let corpus = try XCTUnwrap(json("pdf-statements.json")["cases"] as? [[String: Any]])
        for c in corpus {
            let r = PdfStatementParser.parse(fileName: "s.pdf", text: c["text"] as! String, accountLast4: "1234", zone: zone)
            XCTAssertEqual(r.reader, "bank", c["bank"] as! String)
        }
    }

    // MARK: diagnostics

    func testMaskedReportMatchesTheSharedVector() throws {
        let v = try json("gpay/layout-report.json")
        XCTAssertEqual(LayoutReport.build(text: v["input"] as! String, pages: v["pages"] as! Int, reader: v["reader"] as! String,
                                          rows: v["rows"] as! Int, skipped: v["skipped"] as! [String: Int], totals: v["totals"] as! String),
                       v["expected"] as! String)
    }

    func testReportKeepsNoNameNumberOrId() throws {
        for (name, _) in try cases() {
            let report = LayoutReport.of(text: try read("gpay/\(name).txt"), pages: 1, try fixture(name))
            let body = report.components(separatedBy: "\n---").dropFirst().joined()
            XCTAssertFalse(body.unicodeScalars.contains { (48...56).contains($0.value) }, name)
            for word in ["RAVI", "KUMAR", "ASHA", "SINGH", "example", "Kotak", "SHOP", "रवि"] {
                XCTAssertNil(body.range(of: word, options: .caseInsensitive), "\(name) \(word)")
            }
        }
    }

    func testMessagesSayWhatWentWrong() throws {
        XCTAssertNil(ImportNotice.message(try fixture("totals-match")))
        XCTAssertEqual(ImportNotice.message(try fixture("unreadable")), "Read 1 of about 2 payments; 1 couldn't be read — see skipped lines.")
        XCTAssertEqual(ImportNotice.message(try fixture("totals-mismatch")), "The payments read add up to ₹2,000 sent, but the statement says ₹2,500 sent.")
        XCTAssertEqual(ImportNotice.message(try fixture("all-failed")), "No completed payments to import. 1 failed or pending payment was not imported.")
        XCTAssertEqual(ImportNotice.message(try fixture("hindi")), ImportNotice.NOT_ENGLISH)
        XCTAssertTrue(ImportNotice.needsReport(try fixture("unreadable")))
        XCTAssertFalse(ImportNotice.needsReport(try fixture("totals-match")))
    }
}
