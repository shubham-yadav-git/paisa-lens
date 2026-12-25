import XCTest
@testable import PaisaLens

/// Runs every case in testdata/sms-corpus.json (shared with Android's SmsParserCorpusTest.kt)
/// and reports all mismatches at once.
final class SmsCorpusTests: XCTestCase {

    func testCorpus() throws {
        let url = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
            .appendingPathComponent("testdata/sms-corpus.json")
        let root = try JSONSerialization.jsonObject(with: Data(contentsOf: url)) as! [String: Any]
        let cases = root["cases"] as! [[String: Any]]
        var problems: [String] = []
        for c in cases {
            let id = c["id"] as! String
            let r = SmsParser.parse(sender: c["sender"] as! String, body: c["body"] as! String, timestamp: 1_766_550_000_000)
            guard let e = c["expect"] as? [String: Any] else {
                if let p = r.record { problems.append("\(id): expected no transaction, got \(p.direction) \(p.amountPaise) \(p.kind)") }
                continue
            }
            guard let p = r.record else { problems.append("\(id): not parsed (\(r))"); continue }
            func check(_ name: String, _ want: String?, _ got: String?) {
                if want != got { problems.append("\(id): \(name) want=\(want ?? "nil") got=\(got ?? "nil")") }
            }
            func paise(_ v: Any?) -> String? { (v as? String).flatMap { Amounts.toPaise($0) }.map { String($0) } }
            check("dir", e["dir"] as? String, "\(p.direction)")
            check("amount", paise(e["amount"]), String(p.amountPaise))
            if e.keys.contains("last4") { check("last4", e["last4"] as? String, p.accountLast4) }
            if e.keys.contains("kind") { check("kind", e["kind"] as? String, "\(p.kind)") }
            if e.keys.contains("channel") { check("channel", e["channel"] as? String, "\(p.channel)") }
            if e.keys.contains("ref") { check("ref", e["ref"] as? String, p.ref) }
            if e.keys.contains("balance") { check("balance", paise(e["balance"]), p.balancePaise.map { String($0) }) }
            if e["cp"] is NSNull, let got = p.counterparty { problems.append("\(id): cp want=nil got=\(got)") }
            if let want = (e["cp"] as? String)?.lowercased(), !(p.counterparty?.lowercased().contains(want) ?? false) {
                problems.append("\(id): cp want~=\(want) got=\(p.counterparty ?? "nil")")
            }
        }
        XCTAssertTrue(problems.isEmpty, "\(problems.count) corpus mismatches:\n" + problems.joined(separator: "\n"))
    }
}
