import Foundation

/// Decides how a newly parsed record relates to transactions already stored. Port of Matcher.kt.
///
/// 1. Same raw hash, or for SMS the same text from the same sender within 30 minutes -> duplicate.
/// 2. Same reference number: same direction merges; opposite direction links (reversal/refund offsets,
///    otherwise a transfer between own accounts). Never merged.
/// 3. No shared reference: score on amount, direction, time, account and merchant. Only a record from a
///    *different* source than everything in the transaction can merge, so two real ₹20 payments stay two.
/// 4. Debit and credit of the same amount on two own accounts within minutes -> suggested self-transfer.
enum Matcher {
    static let AUTO_MERGE = 70
    static let ASK = 50
    static let NEAR_DUP_WINDOW_MS: Int64 = 30 * 60_000
    static let LIVE_WINDOW_MS: Int64 = 10 * 60_000

    /// A stored transaction as the matcher sees it.
    struct Candidate {
        let txnId: Int64
        let amountPaise: Int64
        let direction: Direction
        let kind: Kind
        let timestamp: Int64
        let records: [ParsedRecord]
        /// Already one side of a transfer link.
        var linked: Bool = false
        var refs: Set<String> { Set(records.compactMap { $0.ref.map(Matcher.normRef) }) }
        var sources: Set<Source> { Set(records.map(\.source)) }
        var accounts: Set<String> { Set(records.compactMap(\.accountLast4)) }
    }

    enum LinkType: String, Codable { case TRANSFER, OFFSET }

    enum Decision: Equatable {
        case duplicate
        case new
        case merge(txnId: Int64, score: Int)
        case link(txnId: Int64, type: LinkType)
        /// Probably the same payment / a transfer; ask the user. Stored as a new transaction meanwhile.
        case ask(txnId: Int64, score: Int, asTransfer: Bool = false)
    }

    static func normRef(_ r: String) -> String {
        String(r.uppercased().drop(while: { $0 == "0" }))
    }

    private static let OFFSET_KINDS: Set<Kind> = [.REVERSAL, .REFUND]

    /// `book`: the user's accounts. Empty (tests, no accounts known) keeps the original behaviour:
    /// a possible self-transfer is only suggested.
    static func decide(_ record: ParsedRecord, _ candidates: [Candidate], zone: TimeZone = .current, book: AccountBook = .empty) -> Decision {
        // 1. duplicates of an already stored raw record
        for c in candidates {
            for r in c.records {
                if r.rawHash == record.rawHash { return .duplicate }
                if record.source == .SMS && r.source == .SMS && r.sender.caseInsensitiveCompare(record.sender) == .orderedSame &&
                    r.raw.trimmed == record.raw.trimmed && abs(r.timestamp - record.timestamp) <= NEAR_DUP_WINDOW_MS { return .duplicate }
                // The same statement row (text includes its running balance) imported again from a renamed
                // file or with different account digits.
                if record.source == .STATEMENT && r.source == .STATEMENT && r.timestamp == record.timestamp &&
                    !r.raw.isEmpty && r.raw.caseInsensitiveCompare(record.raw) == .orderedSame { return .duplicate }
            }
        }

        if record.kind == .FAILED { return .new }

        // 2. shared reference number
        let ref = record.ref.map(normRef).flatMap { $0.count >= 6 ? $0 : nil }
        if let ref {
            let same = candidates.filter { $0.refs.contains(ref) }
            if let c = same.first(where: { $0.direction == record.direction && $0.amountPaise == record.amountPaise }) {
                return .merge(txnId: c.txnId, score: 100)
            }
            if let c = same.first(where: { $0.direction == record.direction }) {
                return .ask(txnId: c.txnId, score: 60) // same ref, different amount: odd, ask
            }
            if let other = same.first(where: { $0.direction != record.direction }) {
                let offset = OFFSET_KINDS.contains(record.kind) || OFFSET_KINDS.contains(other.kind)
                return .link(txnId: other.txnId, type: offset ? .OFFSET : .TRANSFER)
            }
        }

        // 3. fuzzy match
        var best: (Candidate, Int)? = nil
        var tie = false
        for c in candidates {
            guard let s = score(record, c, normRef: ref, zone: zone, book: book) else { continue }
            if best == nil || s > best!.1 { best = (c, s); tie = false } else if s == best!.1 { tie = true }
        }
        if let (c, s) = best {
            if s >= AUTO_MERGE && !tie { return .merge(txnId: c.txnId, score: s) }
            if s >= ASK { return .ask(txnId: c.txnId, score: s) }
        }

        // 4. a transfer between two of the user's accounts: linked when both are known to be theirs
        // and only one transaction fits (spec my-accounts §5.1), otherwise suggested as before.
        if let acct = record.accountLast4 {
            if !book.isEmpty {
                let me = AccountRules.Side(record)
                let fits = candidates.filter { c in
                    let o = AccountRules.Side(id: c.txnId, c)
                    return record.direction == .DEBIT ? AccountRules.canPair(debit: me, credit: o, book: book, zone: zone)
                                                      : AccountRules.canPair(debit: o, credit: me, book: book, zone: zone)
                }
                if fits.count == 1 { return .link(txnId: fits[0].txnId, type: .TRANSFER) }
            }
            if record.source == .SMS, let c = candidates.first(where: { c in
                c.direction == record.direction.opposite && c.amountPaise == record.amountPaise &&
                    abs(c.timestamp - record.timestamp) <= LIVE_WINDOW_MS &&
                    !c.accounts.isEmpty && !c.accounts.contains(where: { book.same($0, acct) }) &&
                    !(book.isNotMine(acct) && c.accounts.allSatisfy(book.isNotMine))
            }) { return .ask(txnId: c.txnId, score: ASK, asTransfer: true) }
        }
        return .new
    }

    /// Nil when the record cannot be the same payment as `c`.
    static func score(_ r: ParsedRecord, _ c: Candidate, normRef: String?, zone: TimeZone, book: AccountBook = .empty) -> Int? {
        if r.amountPaise != c.amountPaise || r.direction != c.direction { return nil }
        // Two copies from the same feed can't be one payment (two SMS, two rows of one statement).
        // Different statement files (a PhonePe statement and a bank statement) are different feeds.
        if c.records.contains(where: { sameFeed($0, r) }) { return nil }
        // two different reference numbers mean two different payments
        if let nr = normRef, !c.refs.isEmpty, !c.refs.contains(nr) { return nil }
        if let a = r.accountLast4, !c.accounts.isEmpty, !c.accounts.contains(where: { book.same($0, a) }) { return nil }

        let statementInvolved = r.source == .STATEMENT || c.sources.contains(.STATEMENT)
        let orderInvolved = r.source == .ORDER || c.sources.contains(.ORDER)
        let dt = abs(r.timestamp - c.timestamp)
        var score = 0
        if statementInvolved {
            let days = abs(dayOf(r.timestamp, zone) - dayOf(c.timestamp, zone))
            if days > 1 { return nil }
            score += days == 0 ? 50 : 40
        } else if orderInvolved {
            if dt > 36 * 3_600_000 { return nil }
            score += 50
        } else {
            if dt > LIVE_WINDOW_MS { return nil }
            score += 50
            if dt <= 2 * 60_000 { score += 15 }
        }
        if let a = r.accountLast4, c.accounts.contains(where: { book.same($0, a) }) { score += 15 }
        let names = c.records.compactMap(\.counterparty)
        let nameSim = r.counterparty.flatMap { n in names.map { Similarity.merchant(n, $0) }.max() } ?? 0.0
        score += nameSim >= 0.8 ? 25 : (nameSim >= 0.5 ? 15 : 0)
        if orderInvolved && nameSim < 0.5 { return nil } // an order only links to a payment at the same shop
        // A statement row with the same amount on the same day is very likely the same payment,
        // but only auto-merge when something else agrees.
        if statementInvolved && score < AUTO_MERGE && r.counterparty == nil { score = max(score, ASK) }
        return score
    }

    private static func sameFeed(_ a: ParsedRecord, _ b: ParsedRecord) -> Bool {
        a.source == b.source && (a.source != .STATEMENT || a.sender.caseInsensitiveCompare(b.sender) == .orderedSame)
    }

    static func dayOf(_ ts: Int64, _ zone: TimeZone) -> Int {
        var cal = Calendar(identifier: .gregorian); cal.timeZone = zone
        let start = cal.startOfDay(for: Clock.date(ts))
        let c = cal.dateComponents([.year, .month, .day], from: start)
        // Days since a fixed epoch, computed in UTC from the local calendar date (like LocalDate.toEpochDay).
        var utc = Calendar(identifier: .gregorian); utc.timeZone = TimeZone(identifier: "UTC")!
        let d = utc.date(from: c)!
        return Int((d.timeIntervalSince1970 / 86_400).rounded(.down))
    }
}

enum Similarity {
    private static let NOISE = Rx(#"\b(pvt|private|ltd|limited|india|technologies|tech|payments?|online|services?|retail|the|www|com|in|upi)\b"#)
    private static let NON_ALPHA = Rx("[^a-z]")

    /// Canonical merchant key: "swiggy8@ybl" ~ "SWIGGY" ~ "Bundl Technologies (Swiggy)".
    static func key(_ name: String) -> String {
        let n = name.lowercased()
        let beforeAt = n.split(separator: "@", maxSplits: 1, omittingEmptySubsequences: false).first.map(String.init) ?? n
        return NON_ALPHA.replace(NOISE.replace(beforeAt, with: " "), with: "")
    }

    static func merchant(_ a: String, _ b: String) -> Double {
        let ka = key(a), kb = key(b)
        if ka.isEmpty || kb.isEmpty { return 0 }
        if ka == kb { return 1 }
        if (ka.count >= 4 && kb.contains(ka)) || (kb.count >= 4 && ka.contains(kb)) { return 0.9 }
        // bigram Dice coefficient
        func grams(_ s: String) -> [String] {
            let c = Array(s)
            return c.count < 2 ? [] : (0..<(c.count - 1)).map { String(c[$0...$0 + 1]) }
        }
        let ga = grams(ka)
        var gb = grams(kb)
        if ga.isEmpty || gb.isEmpty { return 0 }
        let gbCount = gb.count
        var hits = 0
        for g in ga { if let i = gb.firstIndex(of: g) { hits += 1; gb.remove(at: i) } }
        return 2.0 * Double(hits) / Double(ga.count + gbCount)
    }
}
