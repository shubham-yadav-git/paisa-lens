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

    static func extract(_ doc: PDFDocument, password: String?) -> Result {
        if doc.isLocked {
            guard let p = password, doc.unlock(withPassword: p) else { return .locked }
        }
        var out: [String] = []
        for i in 0..<doc.pageCount {
            if let s = doc.page(at: i)?.string { out.append(s) }
        }
        let text = out.joined(separator: "\n")
        return text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? .failed : .text(text)
    }
}
