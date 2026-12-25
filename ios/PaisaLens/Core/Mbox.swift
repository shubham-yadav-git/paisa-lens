import Foundation

/// Port of Mbox.kt: streams a Google Takeout `.mbox` export one message at a time and extracts
/// sender, subject, date and the readable body (text/plain preferred, else text/html).
/// Attachments are skipped. Only what EmailParser needs is kept.
enum Mbox {
    struct Email: Equatable { let from: String?; let subject: String?; let dateMs: Int64?; let body: String }

    static let MAX_MESSAGE_CHARS = 3_000_000

    /// Calls `onEmail` for each message; returns how many were read.
    @discardableResult
    static func read(lines: AnySequence<String>, _ onEmail: (Email) -> Void) -> Int {
        var count = 0
        var buf: [String] = []
        var size = 0
        var inMessage = false
        func flush() {
            if inMessage && !buf.isEmpty {
                if let e = parseMessage(buf.joined(separator: "\n")) { onEmail(e) }
                count += 1
            }
            buf.removeAll(keepingCapacity: true); size = 0
        }
        for line in lines {
            if line.hasPrefix("From ") { flush(); inMessage = true; continue }
            if !inMessage || size > MAX_MESSAGE_CHARS { continue }
            var l = line
            if l.hasPrefix(">"), l.drop(while: { $0 == ">" }).hasPrefix("From ") { l.removeFirst() }
            buf.append(l); size += l.utf8.count + 1
        }
        flush()
        return count
    }

    /// Streams a file line by line (64 KB chunks), so big exports never load whole.
    static func read(fileURL: URL, _ onEmail: (Email) -> Void) throws -> Int {
        let fh = try FileHandle(forReadingFrom: fileURL)
        defer { try? fh.close() }
        let seq = AnySequence { () -> AnyIterator<String> in
            var pending = Data()
            var done = false
            return AnyIterator {
                while true {
                    if let nl = pending.firstIndex(of: 0x0A) {
                        var lineData = pending[pending.startIndex..<nl]
                        if lineData.last == 0x0D { lineData = lineData.dropLast() }
                        pending = Data(pending[(nl + 1)...])
                        return String(decoding: lineData, as: UTF8.self)
                    }
                    if done {
                        if pending.isEmpty { return nil }
                        defer { pending = Data() }
                        return String(decoding: pending, as: UTF8.self)
                    }
                    let chunk = fh.readData(ofLength: 65_536)
                    if chunk.isEmpty { done = true } else { pending.append(chunk) }
                }
            }
        }
        return read(lines: seq, onEmail)
    }

    static func parseMessage(_ raw: String) -> Email? {
        let (headers, body) = splitHeaders(raw)
        if headers.isEmpty { return nil }
        guard let text = bodyText(headers, body) else { return nil }
        return Email(from: headers["from"].map(decodeWords), subject: headers["subject"].map(decodeWords),
                     dateMs: headers["date"].flatMap(parseDate), body: text)
    }

    static func splitHeaders(_ part: String) -> ([String: String], String) {
        let s = part.replacingOccurrences(of: "\r\n", with: "\n")
        let headEnd = s.range(of: "\n\n")
        let head = headEnd.map { String(s[..<$0.lowerBound]) } ?? s
        let body = headEnd.map { String(s[$0.upperBound...]) } ?? ""
        var map: [String: String] = [:]
        var name: String?
        var value = ""
        func put() { if let n = name, map[n] == nil { map[n] = value.trimmed }; name = nil; value = "" }
        for line in head.split(separator: "\n", omittingEmptySubsequences: false) {
            if let c = line.first, (c == " " || c == "\t"), name != nil { value += " " + line.trimmingCharacters(in: .whitespaces); continue }
            put()
            if let i = line.firstIndex(of: ":"), i != line.startIndex {
                name = line[..<i].trimmingCharacters(in: .whitespaces).lowercased()
                value = String(line[line.index(after: i)...])
            }
        }
        put()
        return (map, body)
    }

    private static func param(_ header: String?, _ key: String) -> String? {
        guard let h = header, let m = Rx(#";\s*"# + key + #"\s*=\s*(?:"([^"]*)"|([^;\s]+))"#, ignoreCase: true).find(h) else { return nil }
        return m.g(1).isEmpty ? m.g(2) : m.g(1)
    }

    private static func mainType(_ headers: [String: String]) -> String {
        (headers["content-type"]?.split(separator: ";").first.map { $0.trimmingCharacters(in: .whitespaces).lowercased() }) ?? "text/plain"
    }

    private static func bodyText(_ headers: [String: String], _ body: String, depth: Int = 0) -> String? {
        let type = mainType(headers)
        if type.hasPrefix("multipart/") && depth < 6 {
            guard let boundary = param(headers["content-type"], "boundary") else { return nil }
            var parts = body.components(separatedBy: "--" + boundary).dropFirst()
            if let end = parts.firstIndex(where: { $0.hasPrefix("--") }) { parts = parts[..<end] }
            var html: String?
            for p in parts {
                let (h, b) = splitHeaders(String(p.drop(while: { $0 == "\n" })))
                if (h["content-disposition"] ?? "").lowercased().hasPrefix("attachment") { continue }
                let t = mainType(h)
                if t.hasPrefix("multipart/") { if let x = bodyText(h, b, depth: depth + 1) { return x }; continue }
                if t == "text/plain" { return decode(h, b) }
                if t == "text/html" && html == nil { html = decode(h, b) }
            }
            return html
        }
        guard type == "text/plain" || type == "text/html" else { return nil }
        return decode(headers, body)
    }

    private static func encoding(_ headers: [String: String]) -> String.Encoding {
        switch param(headers["content-type"], "charset")?.lowercased() {
        case "iso-8859-1", "latin1", "us-ascii": return .isoLatin1
        case "windows-1252", "cp1252": return .windowsCP1252
        case "utf-16": return .utf16
        default: return .utf8
        }
    }

    private static func string(_ d: Data, _ enc: String.Encoding) -> String {
        String(data: d, encoding: enc) ?? String(decoding: d, as: UTF8.self)
    }

    private static func decode(_ headers: [String: String], _ body: String) -> String {
        let enc = encoding(headers)
        switch headers["content-transfer-encoding"]?.trimmed.lowercased() {
        case "base64":
            let compact = body.filter { !$0.isWhitespace }
            return Data(base64Encoded: compact, options: .ignoreUnknownCharacters).map { string($0, enc) } ?? ""
        case "quoted-printable":
            return string(quotedPrintable(body, q: false), enc)
        default:
            return body
        }
    }

    static func quotedPrintable(_ s: String, q: Bool) -> Data {
        let src = q ? s.replacingOccurrences(of: "_", with: " ") : Rx(#"=\r?\n"#).replace(s, with: "")
        var out = Data()
        let bytes = Array(src.utf8)
        var i = 0
        func hex(_ b: UInt8) -> UInt8? {
            switch b { case 48...57: return b - 48; case 65...70: return b - 55; case 97...102: return b - 87; default: return nil }
        }
        while i < bytes.count {
            if bytes[i] == 61, i + 2 < bytes.count, let h = hex(bytes[i + 1]), let l = hex(bytes[i + 2]) {
                out.append(h << 4 | l); i += 3; continue
            }
            out.append(bytes[i]); i += 1
        }
        return out
    }

    private static let ENCODED_WORD = Rx(#"=\?([^?]+)\?([BbQq])\?([^?]*)\?="#)

    /// RFC 2047 "=?UTF-8?B?...?=" words in headers.
    static func decodeWords(_ h: String) -> String {
        let joined = Rx(#"\?=\s+=\?"#).replace(h, with: "?==?")
        let ns = joined as NSString
        var out = ""
        var last = 0
        for m in ENCODED_WORD.findAll(joined) {
            out += ns.substring(with: NSRange(location: last, length: m.range.location - last))
            let enc: String.Encoding = m.g(1).lowercased().contains("8859") ? .isoLatin1 : .utf8
            let data: Data? = m.g(2).uppercased() == "B" ? Data(base64Encoded: m.g(3), options: .ignoreUnknownCharacters) : quotedPrintable(m.g(3), q: true)
            out += data.map { string($0, enc) } ?? m.g(0)
            last = m.range.location + m.range.length
        }
        out += ns.substring(from: last)
        return out.trimmed
    }

    private static let DATE = Rx(#"(\d{1,2})\s+(jan|feb|mar|apr|may|jun|jul|aug|sep|oct|nov|dec)[a-z]*\s+(\d{2,4})\s+(\d{1,2}):(\d{2})(?::(\d{2}))?\s*([+-]\d{4}|gmt|ut|utc|z)?"#, ignoreCase: true)
    private static let MONTHS = ["jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec"]

    /// RFC 2822 date to epoch millis.
    static func parseDate(_ h: String) -> Int64? {
        guard let m = DATE.find(h) else { return nil }
        var year = Int(m.g(3)) ?? 0; if year < 100 { year += 2000 }
        guard let month = MONTHS.firstIndex(of: String(m.g(2).lowercased().prefix(3))) else { return nil }
        let zone = m.g(7).lowercased()
        var offset = 0
        if zone.hasPrefix("+") || zone.hasPrefix("-"), zone.count == 5 {
            let digits = Array(zone.dropFirst())
            offset = (Int(String(digits[0...1])) ?? 0) * 3600 + (Int(String(digits[2...3])) ?? 0) * 60
            if zone.hasPrefix("-") { offset = -offset }
        }
        var cal = Calendar(identifier: .gregorian)
        cal.timeZone = TimeZone(secondsFromGMT: offset) ?? .gmt
        let c = DateComponents(year: year, month: month + 1, day: Int(m.g(1)), hour: Int(m.g(4)), minute: Int(m.g(5)), second: Int(m.g(6)) ?? 0)
        return cal.date(from: c).map(Clock.ms)
    }
}
