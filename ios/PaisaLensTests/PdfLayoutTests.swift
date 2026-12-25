import XCTest
import PDFKit
import UIKit
@testable import PaisaLens

/// Real statement layouts: tables stored column by column, newest-first order, serial numbers.
@MainActor
final class PdfLayoutTests: XCTestCase {
    let zone = TimeZone(identifier: "Asia/Kolkata")!

    /// Draws a table one COLUMN at a time (all dates, then narrations, then amounts), as many
    /// bank PDFs store it, so the file's text order is not the visual row order.
    func columnWisePdf(_ rows: [[String]], xs: [CGFloat]) -> Data {
        UIGraphicsPDFRenderer(bounds: CGRect(x: 0, y: 0, width: 612, height: 792)).pdfData { ctx in
            ctx.beginPage()
            let attrs: [NSAttributedString.Key: Any] = [.font: UIFont.systemFont(ofSize: 9)]
            for col in 0..<xs.count {
                for (r, row) in rows.enumerated() where col < row.count && !row[col].isEmpty {
                    (row[col] as NSString).draw(at: CGPoint(x: xs[col], y: 60 + CGFloat(r) * 18), withAttributes: attrs)
                }
            }
        }
    }

    func testColumnWiseTableKeepsRowsTogether() throws {
        let rows = [
            ["Date", "Narration", "Withdrawal", "Deposit", "Balance"],
            ["", "Opening Balance", "", "", "11,000.00"],
            ["24/12/2026", "UPI-SWIGGY-436512345678", "450.00", "", "10,550.00"],
            ["25/12/2026", "NEFT CR-ACME PVT LTD-SALARY", "", "85,000.00", "95,550.00"],
            ["26/12/2026", "POS BIG BAZAAR", "1,550.00", "", "94,000.00"],
        ]
        let pdf = columnWisePdf(rows, xs: [30, 110, 330, 410, 490])
        guard case .text(let t) = PdfText.extract(PDFDocument(data: pdf)!, password: nil) else { return XCTFail("no text") }
        let rep = PdfStatementParser.parse(fileName: "s.pdf", text: t, accountLast4: "1234", zone: zone)
        XCTAssertEqual(rep.records.map(\.amountPaise), [450_00, 85_000_00, 1_550_00], t)
        XCTAssertEqual(rep.records.map(\.direction), [.DEBIT, .CREDIT, .DEBIT], t)
        XCTAssertEqual(rep.records.first?.counterparty?.uppercased().contains("SWIGGY"), true, t)
    }

    func testNewestFirstStatementWithoutOpeningBalance() {
        let text = """
        Date Narration Withdrawal Deposit Balance
        27/12/2026 UPI-ZEPTO-436512345003 99.00 94,451.00
        26/12/2026 POS BIG BAZAAR 1,550.00 94,550.00
        25/12/2026 NEFT CR-ACME PVT LTD-SALARY 85,000.00 96,100.00
        24/12/2026 UPI-SWIGGY-436512345000 450.00 11,100.00
        23/12/2026 UPI-RENT-436512345001 15,000.00 11,550.00
        """
        let rep = PdfStatementParser.parse(fileName: "s.pdf", text: text, accountLast4: "1234", zone: zone)
        XCTAssertEqual(rep.records.map(\.direction), [.DEBIT, .DEBIT, .CREDIT, .DEBIT])
        XCTAssertEqual(rep.records.map(\.amountPaise), [99_00, 1_550_00, 85_000_00, 450_00])
        XCTAssertEqual(rep.skippedRows, 1)
    }

    func testSerialNumberColumnBeforeTheDate() {
        let text = """
        S No. Value Date Transaction Date Cheque Number Transaction Remarks Withdrawal Amount Deposit Amount Balance
        Opening Balance 20,000.00
        1 01/12/2026 01/12/2026 UPI/436512345000/SWIGGY 450.00 19,550.00
        2 02/12/2026 02/12/2026 UPI/436512345001/Ramesh Kumar 2,000.00 21,550.00
        10 03-Dec-2026 03-Dec-2026 ATM WDL 5,000.00 16,550.00
        """
        let rep = PdfStatementParser.parse(fileName: "icici.pdf", text: text, accountLast4: "1234", zone: zone)
        XCTAssertEqual(rep.records.map(\.direction), [.DEBIT, .CREDIT, .DEBIT])
    }

    func testSummaryAtTheEndDoesNotResetTheBalanceChain() {
        let text = """
        Opening Balance 1,000.00
        01/12/2026 UPI-SWIGGY 100.00 900.00
        02/12/2026 UPI-ZOMATO 200.00 700.00
        STATEMENT SUMMARY Opening Balance 1,000.00 Closing Balance 700.00
        """
        let rep = PdfStatementParser.parse(fileName: "s.pdf", text: text, accountLast4: "1234", zone: zone)
        XCTAssertEqual(rep.records.map(\.direction), [.DEBIT, .DEBIT])
        XCTAssertEqual(rep.skippedRows, 0)
    }
}
