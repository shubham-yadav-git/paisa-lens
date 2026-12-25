import Foundation

/// Remembers a deleted *payment*, not just its messages, so a copy of it arriving later from a
/// different source (its row in next month's statement, an email receipt) is skipped too.
///
/// Stored as a key among the deleted hashes (no schema change, carried by backups).
/// Same text format on Android and iOS:
///   pay~1|<amountPaise>|<DIRECTION>|<KIND>|<txnTimestamp>|<rec>;<rec>...
///   rec = <SOURCE>,<timestamp>,<ref>,<accountLast4>,<counterparty as UTF-8 hex>,<timeKnown 1|0>
enum DeletedPayments {
    static let prefix = "pay~1|"

    static func keyPrefix(amountPaise: Int64) -> String { "\(prefix)\(amountPaise)|" }

    static func encode(amountPaise: Int64, direction: Direction, kind: Kind, timestamp: Int64, records: [ParsedRecord]) -> String? {
        let recs = records.filter { $0.source != .MANUAL }.prefix(8)
        if recs.isEmpty { return nil }
        let body = recs.map { r in
            [r.source.rawValue, String(r.timestamp), clean(r.ref), clean(r.accountLast4),
             Array((r.counterparty ?? "").utf8).map { String(format: "%02x", $0) }.joined(), r.timeKnown ? "1" : "0"].joined(separator: ",")
        }.joined(separator: ";")
        return "\(prefix)\(amountPaise)|\(direction.rawValue)|\(kind.rawValue)|\(timestamp)|\(body)"
    }

    /// A ghost candidate for `Matcher.decide`; nil when the key is not one of ours or is malformed.
    static func decode(_ key: String, ghostId: Int64) -> Matcher.Candidate? {
        guard key.hasPrefix(prefix) else { return nil }
        let parts = key.dropFirst(prefix.count).split(separator: "|", maxSplits: 4, omittingEmptySubsequences: false).map(String.init)
        guard parts.count == 5, let amount = Int64(parts[0]), let dir = Direction(rawValue: parts[1]),
              let kind = Kind(rawValue: parts[2]), let ts = Int64(parts[3]) else { return nil }
        var recs: [ParsedRecord] = []
        for rec in parts[4].split(separator: ";").map(String.init) {
            let f = rec.split(separator: ",", omittingEmptySubsequences: false).map(String.init)
            guard f.count >= 5, let src = Source(rawValue: f[0]), let rts = Int64(f[1]) else { return nil }
            var bytes: [UInt8] = []
            var i = f[4].startIndex
            while i < f[4].endIndex {
                let j = f[4].index(i, offsetBy: 2, limitedBy: f[4].endIndex) ?? f[4].endIndex
                guard let b = UInt8(f[4][i..<j], radix: 16) else { return nil }
                bytes.append(b); i = j
            }
            let cp = String(decoding: bytes, as: UTF8.self)
            recs.append(ParsedRecord(source: src, sender: "", timestamp: rts, amountPaise: amount, direction: dir, kind: kind,
                                     ref: f[2].isEmpty ? nil : f[2], accountLast4: f[3].isEmpty ? nil : f[3],
                                     counterparty: cp.isEmpty ? nil : cp, rawHash: "", raw: "",
                                     timeKnown: f.count > 5 ? f[5] != "0" : true))
        }
        if recs.isEmpty { return nil }
        return Matcher.Candidate(txnId: ghostId, amountPaise: amount, direction: dir, kind: kind, timestamp: ts, records: recs)
    }

    /// True when `record` is a copy of one of the deleted payments (a certain match, not a maybe).
    static func matches(_ record: ParsedRecord, _ ghosts: [Matcher.Candidate], zone: TimeZone, learned: Set<MerchantPair.Key> = []) -> Bool {
        if ghosts.isEmpty { return false }
        var evidence = DuplicateEvidence(learned: learned)
        evidence.pairOneToOne = false
        switch Matcher.decide(record, ghosts, zone: zone, evidence: evidence) {
        case .duplicate, .merge: return true
        default: return false
        }
    }

    private static func clean(_ s: String?) -> String { (s ?? "").filter { $0 != "," && $0 != ";" && $0 != "|" } }
}
