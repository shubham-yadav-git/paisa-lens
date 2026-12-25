import XCTest
import PDFKit
import UIKit
@testable import PaisaLens

/// End to end: a PDF drawn here → PDFKit text → statement rows → repository. Includes a
/// password-protected PDF, which many Indian bank statements are.
@MainActor
final class PdfImportTests: XCTestCase {
    let lines = [
        "Statement of Account  A/c XXXX1234",
        "Date Narration Withdrawal Deposit Balance",
        "Opening Balance 11,000.00",
        "24/12/26 UPI-SWIGGY-swiggy@icici-436512345678 450.00 10,550.00",
        "25/12/26 NEFT CR-ACME PVT LTD-SALARY 85,000.00 95,550.00",
    ]

    func makePdf() -> Data {
        let r = UIGraphicsPDFRenderer(bounds: CGRect(x: 0, y: 0, width: 612, height: 792))
        return r.pdfData { ctx in
            ctx.beginPage()
            for (i, l) in lines.enumerated() {
                (l as NSString).draw(at: CGPoint(x: 36, y: 40 + i * 22), withAttributes: [.font: UIFont.systemFont(ofSize: 11)])
            }
        }
    }

    func testPlainPdf() throws {
        guard case .text(let t) = PdfText.extract(PDFDocument(data: makePdf())!, password: nil) else { return XCTFail("no text") }
        let rep = PdfStatementParser.parse(fileName: "s.pdf", text: t, accountLast4: "1234", zone: TimeZone(identifier: "Asia/Kolkata")!)
        XCTAssertEqual(rep.records.count, 2, t)
        XCTAssertEqual(rep.records.first?.amountPaise, 45000)
        XCTAssertEqual(rep.records.first?.direction, .DEBIT)
        XCTAssertEqual(rep.records.last?.direction, .CREDIT)
    }

    func testPasswordProtectedPdf() throws {
        let doc = PDFDocument(data: makePdf())!
        let url = FileManager.default.temporaryDirectory.appendingPathComponent("locked-\(UUID().uuidString).pdf")
        defer { try? FileManager.default.removeItem(at: url) }
        XCTAssertTrue(doc.write(to: url, withOptions: [.userPasswordOption: "01011990", .ownerPasswordOption: "owner-01011990"]))
        XCTAssertEqual(PdfText.extract(url, password: nil), .locked)
        XCTAssertEqual(PdfText.extract(url, password: "wrong"), .locked)
        guard case .text(let t) = PdfText.extract(url, password: "01011990") else { return XCTFail("not unlocked") }
        XCTAssertTrue(t.contains("SWIGGY"))
    }

    func testImportFileThroughAppModel() throws {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent("stmt-\(UUID().uuidString).pdf")
        try makePdf().write(to: url)
        defer { try? FileManager.default.removeItem(at: url) }
        let model = AppModel.shared
        let before = model.repo.txns.count
        guard case .statement(let m, let id) = model.importFile(url, accountLast4: "1234") else { return XCTFail() }
        XCTAssertEqual(model.repo.txns.count - before, 2, m)
        // The statement's figures are kept for its reconciliation report.
        let s = try XCTUnwrap(model.repo.statementImports[id])
        XCTAssertEqual(s.accountKey, "acct:1234")
        XCTAssertEqual(s.openingPaise, 11_000_00)
        XCTAssertEqual(s.closingPaise, 95_550_00)
        XCTAssertEqual(s.rows, 2)
        XCTAssertEqual(model.reconReport(try XCTUnwrap(model.reconRequest(statementId: id))).statementCheck?.differencePaise, 0)
    }
}
