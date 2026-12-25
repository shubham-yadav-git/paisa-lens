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

    /// iOS-side extra cases (candidates for the shared corpus).
    func testExtraCases() {
        let t: Int64 = 1_766_550_000_000
        // A statement that mentions paying by debit card / a pay link is still a statement.
        let s = CardAlerts.parse(sender: "AD-HDFCBK", body: "HDFC Bank Credit Card XX5678 Statement: Total Due Rs.18,240.50, Min Due Rs.920.00, Due Date 05/01/2027. Pay via UPI/Debit Card: bit.ly/hdfcpay", timestamp: t)
        XCTAssertEqual(s?.type, .STATEMENT)
        XCTAssertEqual(s?.amountPaise, 18_240_50)
        // Promotions with a card number: no limit event.
        XCTAssertNil(CardAlerts.parse(sender: "AD-HDFCBK", body: "Your Credit Card XX5678 is eligible for limit increase. Avl Limit: Rs 50,000. Apply now", timestamp: t))
        // OTP never.
        XCTAssertNil(CardAlerts.parse(sender: "AD-HDFCBK", body: "OTP 123456 for txn of Rs 500 on HDFC Credit Card XX5678. Avl Limit Rs 50,000", timestamp: t))
        // E-mandate "is due" isn't a statement.
        XCTAssertNil(CardAlerts.parse(sender: "AD-HDFCBK", body: "E-mandate: Rs 499 is due on your HDFC Credit Card XX5678 on 05-01-27 for NETFLIX", timestamp: t))
        // No sender (Shortcut without Sender): issuer from the text, "Card" when none.
        XCTAssertEqual(CardAlerts.parse(sender: "IOSMSG", body: "Your Credit Card XX1111 statement: Total amount due Rs 1,000.00 due by 15-Jan-27", timestamp: t)?.issuer, "Card")
        XCTAssertEqual(CardAlerts.parse(sender: "IOSMSG", body: "Reminder: Rs.4,500.00 is due on your Kotak Credit Card x4455 by 15-Jan-27.", timestamp: t)?.issuer, "Kotak")
        // Personal sender: never.
        XCTAssertNil(CardAlerts.parse(sender: "+919876543210", body: "Reminder: Rs.4,500.00 is due on your Kotak Credit Card x4455 by 15-Jan-27.", timestamp: t))
    }
}
