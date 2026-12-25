import XCTest
import PDFKit
import UIKit
@testable import PaisaLens

/// testdata/pdf-statements.json: each popular Indian bank's statement layout (shared with Android).
/// Checked twice: as extracted text, and drawn into a real PDF one column at a time (the way many
/// bank PDFs store tables) and read back through PdfText.
@MainActor
final class PdfStatementCorpusTests: XCTestCase {
    let zone = TimeZone(identifier: "Asia/Kolkata")!

    struct Case { let bank: String; let text: String; let want: [String]; let kws: [String]; let skipped: Int }

    func cases() throws -> [Case] {
        let url = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
            .appendingPathComponent("testdata/pdf-statements.json")
        let root = try JSONSerialization.jsonObject(with: Data(contentsOf: url)) as! [String: Any]
        return (root["cases"] as! [[String: Any]]).map { c in
            let exp = c["expected"] as! [[String: Any]]
            return Case(bank: c["bank"] as! String, text: c["text"] as! String,
                        want: exp.map { "\($0["date"]!) \($0["amountPaise"]!) \($0["direction"]!)" },
                        kws: exp.map { $0["descContains"] as! String }, skipped: c["skipped"] as! Int)
        }
    }

    func describe(_ rep: StatementImporter.Report) -> [String] {
        let f = DateFormatter(); f.timeZone = zone; f.dateFormat = "yyyy-MM-dd"; f.locale = Locale(identifier: "en_US_POSIX")
        return rep.records.map { "\(f.string(from: Date(timeIntervalSince1970: Double($0.timestamp) / 1000))) \($0.amountPaise) \($0.direction.rawValue)" }
    }

    func check(_ c: Case, _ rep: StatementImporter.Report, _ how: String, _ failures: inout [String]) {
        let got = describe(rep)
        if got != c.want { failures.append("\(c.bank) [\(how)]:\n  want \(c.want)\n  got  \(got)"); return }
        for (i, kw) in c.kws.enumerated() where !rep.records[i].raw.localizedCaseInsensitiveContains(kw) {
            failures.append("\(c.bank) [\(how)]: row \(i + 1) lost its narration (\(kw))")
        }
        if rep.skippedRows != c.skipped { failures.append("\(c.bank) [\(how)]: skipped \(rep.skippedRows), want \(c.skipped)") }
    }

    func testEveryBankLayoutAsText() throws {
        var failures: [String] = []
        let all = try cases()
        for c in all { check(c, PdfStatementParser.parse(fileName: "\(c.bank).pdf", text: c.text, accountLast4: "1234", zone: zone), "text", &failures) }
        XCTAssertEqual(all.count, 13)
        XCTAssertTrue(failures.isEmpty, failures.joined(separator: "\n"))
    }

    /// Cells are separated by two spaces in the corpus; draw cell k of every row before cell k+1.
    func columnWisePdf(_ text: String) -> Data {
        let rows = text.components(separatedBy: "\n").map { $0.components(separatedBy: "  ").filter { !$0.isEmpty } }
        let cols = rows.map(\.count).max() ?? 1
        let attrs: [NSAttributedString.Key: Any] = [.font: UIFont.systemFont(ofSize: 5.5)]
        // Column x positions wide enough for each column's longest cell.
        var xs: [CGFloat] = [20]
        for k in 0..<cols {
            let w = rows.compactMap { k < $0.count ? ($0[k] as NSString).size(withAttributes: attrs).width : nil }.max() ?? 10
            xs.append(xs[k] + w + 8)
        }
        let width = max(612, xs.last! + 20)
        return UIGraphicsPDFRenderer(bounds: CGRect(x: 0, y: 0, width: width, height: 792)).pdfData { ctx in
            ctx.beginPage()
            for k in 0..<cols {
                for (r, row) in rows.enumerated() where k < row.count {
                    (row[k] as NSString).draw(at: CGPoint(x: xs[k], y: 40 + CGFloat(r) * 14), withAttributes: attrs)
                }
            }
        }
    }

    func testEveryBankLayoutAsColumnWisePdf() throws {
        var failures: [String] = []
        for c in try cases() {
            guard let doc = PDFDocument(data: columnWisePdf(c.text)), case .text(let t) = PdfText.extract(doc, password: nil) else {
                failures.append("\(c.bank): no text"); continue
            }
            check(c, PdfStatementParser.parse(fileName: "\(c.bank).pdf", text: t, accountLast4: "1234", zone: zone), "pdf", &failures)
        }
        XCTAssertTrue(failures.isEmpty, failures.joined(separator: "\n"))
    }
}
