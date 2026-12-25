import Foundation
import PDFKit

/// Text from a PDF statement, on device with PDFKit. Many Indian bank statements are
/// password-protected (often DOB or customer id), so a locked file asks for the password.
enum PdfText {
    enum Result: Equatable { case text(String), locked, failed }

    static func extract(_ url: URL, password: String?) -> Result {
        guard let doc = PDFDocument(url: url) else { return .failed }
        return extract(doc, password: password)
    }

    /// Pages in the file, for the layout report; 0 when it can't be opened.
    static func pageCount(_ url: URL) -> Int { PDFDocument(url: url)?.pageCount ?? 0 }

    static func extract(_ doc: PDFDocument, password: String?) -> Result {
        if doc.isLocked {
            guard let p = password, doc.unlock(withPassword: p) else { return .locked }
        }
        var out: [String] = []
        for i in 0..<doc.pageCount {
            guard let page = doc.page(at: i) else { continue }
            let rows = lines(of: page)
            if !rows.isEmpty { out.append(rows.joined(separator: "\n")) } else if let s = page.string { out.append(s) }
        }
        let text = out.joined(separator: "\n")
        return text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? .failed : .text(text)
    }

    /// The page's text as visual rows, top to bottom, each row's pieces left to right. PDFKit's
    /// `page.string` follows the order the file stores text in, and many bank statements store a
    /// table column by column (all dates, then all narrations, then all amounts), which loses which
    /// amount belongs to which date. Rebuilding rows from positions keeps each transaction together.
    static func lines(of page: PDFPage) -> [String] {
        guard let all = page.selection(for: page.bounds(for: .mediaBox)) else { return [] }
        struct Piece { let midY: CGFloat; let minX: CGFloat; let height: CGFloat; let text: String }
        var pieces: [Piece] = []
        for sel in all.selectionsByLine() {
            let text = (sel.string ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            if text.isEmpty { continue }
            let b = sel.bounds(for: page)
            pieces.append(Piece(midY: b.midY, minX: b.minX, height: max(b.height, 1), text: text))
        }
        // PDF y grows upwards: top of the page first.
        pieces.sort { $0.midY != $1.midY ? $0.midY > $1.midY : $0.minX < $1.minX }
        var rows: [[Piece]] = []
        for p in pieces {
            if let last = rows.last, let ref = last.first,
               abs(ref.midY - p.midY) <= max(2, min(ref.height, p.height) * 0.5) {
                rows[rows.count - 1].append(p)
            } else {
                rows.append([p])
            }
        }
        return rows.map { $0.sorted { $0.minX < $1.minX }.map(\.text).joined(separator: "  ") }
    }
}
