import XCTest
@testable import PaisaLens

/// Runs every case in testdata/card-sms.json (shared with Android's CardAlerts corpus test)
/// and reports all mismatches at once.
final class CardAlertsCorpusTests: XCTestCase {

    func testCorpus() throws {
        let url = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
            .appendingPathComponent("testdata/card-sms.json")
        let root = try JSONSerialization.jsonObject(with: Data(contentsOf: url)) as! [String: Any]
        let cases = root["cases"] as! [[String: Any]]
        XCTAssertGreaterThanOrEqual(cases.count, 14)
        var problems: [String] = []
        for c in cases {
            let id = c["id"] as! String
            let ev = CardAlerts.parse(sender: c["sender"] as! String, body: c["body"] as! String, timestamp: 1_766_550_000_000)
            guard let e = c["expect"] as? [String: Any] else {
                if let ev { problems.append("\(id): expected no card event, got \(ev.type) \(ev.amountPaise)") }
                continue
            }
            guard let ev else { problems.append("\(id): no card event"); continue }
            func check(_ name: String, _ want: String?, _ got: String?) {
                if want != got { problems.append("\(id): \(name) want=\(want ?? "nil") got=\(got ?? "nil")") }
            }
            func paise(_ v: Any?) -> String? { (v as? String).flatMap { Amounts.toPaise($0) }.map { String($0) } }
            check("type", e["type"] as? String, ev.type.rawValue)
            check("card", e["card"] as? String, ev.cardLast4)
            check("issuer", e["issuer"] as? String, ev.issuer)
            switch ev.type {
            case .STATEMENT:
                check("totalDue", paise(e["totalDue"]), String(ev.amountPaise))
                if e.keys.contains("minDue") { check("minDue", paise(e["minDue"]), ev.minDuePaise.map { String($0) }) }
                if e.keys.contains("dueDate") {
                    let got = ev.dueDate.map { d -> String in let c = EpochDay.civil(d); return String(format: "%04d-%02d-%02d", c.year, c.month, c.day) }
                    check("dueDate", e["dueDate"] as? String, got)
                }
            case .LIMIT: check("availableLimit", paise(e["availableLimit"]), String(ev.amountPaise))
            case .CREDIT_LIMIT: check("creditLimit", paise(e["creditLimit"]), String(ev.amountPaise))
            }
        }
        XCTAssertTrue(problems.isEmpty, "\(problems.count) card corpus mismatches:\n" + problems.joined(separator: "\n"))
    }
}
