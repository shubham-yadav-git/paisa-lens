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
    /// Two exact times further apart than this are two payments (bank messages and notifications).
    static let FAR_APART_MS: Int64 = 30 * 60_000
    /// Balance-proven: the same payment.
    static let PROVEN = 100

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

    /// The record's reference when it is long enough to identify a payment.
    static func usableRef(_ r: ParsedRecord) -> String? { r.ref.map(normRef).flatMap { $0.count >= 6 ? $0 : nil } }

    /// Why two records were combined. Raw values are the `merge_reasons.code` / backup values on both platforms.
    enum MergeCode: String, Codable, CaseIterable { case ref, balance, balanceChain = "balance_chain", merchant, similar, time, confirmed }

    /// Why a pair can't (or won't) be called one payment (the per-transaction duplicate check).
    enum RuledOut: Equatable {
        case failed, amount, direction, sameFeed, reference, account, farApart, days, orderWindow
        case balanceTwo, saidDifferent, differentMerchant, notEnough
        /// Set by the repository: a transfer / refund pair, or a reconciliation adjustment.
        case linked, adjustment, answered
    }

    /// The balances' say: printed on both sides first, else the account's balance chain.
    static func balanceVerdict(_ r: ParsedRecord, _ c: Candidate, book: AccountBook, evidence: DuplicateEvidence) -> (verdict: BalanceVerdict, chained: Bool) {
        var v = BalanceEvidence.direct(r, c, book: book)
        if v == .same && evidence.reversedBetween(r, c) { v = .unknown }
        if v != .unknown { return (v, false) }
        return (evidence.chain(r, c), true)
    }

    /// The reason behind a merge of `r` into `c`, from the rules `decide` used, and the record of
    /// `c` that shows it. Strongest evidence first.
    static func mergeReason(_ r: ParsedRecord, _ c: Candidate, book: AccountBook = .empty,
                            evidence: DuplicateEvidence = DuplicateEvidence()) -> (code: MergeCode, with: ParsedRecord?) {
        let closest = c.records.min { abs($0.timestamp - r.timestamp) < abs($1.timestamp - r.timestamp) }
        if let ref = usableRef(r), let o = c.records.first(where: { $0.ref.map(normRef) == ref }) { return (.ref, o) }
        let balance = balanceVerdict(r, c, book: book, evidence: evidence)
        if balance.verdict == .same {
            if balance.chained { return (.balanceChain, closest) }
            return (.balance, c.records.first { $0.balancePaise == r.balancePaise } ?? closest)
        }
        if let n = r.counterparty {
            let scored = c.records.compactMap { o in o.counterparty.map { (o, evidence.aliases.similarity(n, $0, learned: evidence.learned)) } }
            if let best = scored.max(by: { $0.1 < $1.1 }), best.1 >= 0.5 { return (best.1 >= 0.8 ? .merchant : .similar, best.0) }
        }
        return (.time, closest)
    }

    private static let OFFSET_KINDS: Set<Kind> = [.REVERSAL, .REFUND]

    /// `book`: the user's accounts. Empty (tests, no accounts known) keeps the original behaviour:
    /// a possible self-transfer is only suggested.
    static func decide(_ record: ParsedRecord, _ candidates: [Candidate], zone: TimeZone = .current, book: AccountBook = .empty,
                       evidence: DuplicateEvidence = DuplicateEvidence()) -> Decision {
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
        let ref = usableRef(record)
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

        // 3. balances, then fuzzy match
        var proven: [Candidate] = []
        var best: [(Candidate, Int)] = []
        for c in candidates {
            guard mayBeSame(record, c, normRef: ref, zone: zone, book: book) else { continue }
            let balance = balanceVerdict(record, c, book: book, evidence: evidence).verdict
            if balance == .two { continue } // never merged, never asked
            if balance == .same { proven.append(c); continue }
            if knownDifferent(record, c, zone: zone, evidence: evidence) { continue }
            guard let s = score(record, c, zone: zone, book: book, evidence: evidence) else { continue }
            if best.isEmpty || s > best[0].1 { best = [(c, s)] } else if s == best[0].1 { best.append((c, s)) }
        }
        if !proven.isEmpty {
            if proven.count == 1 { return .merge(txnId: proven[0].txnId, score: PROVEN) }
            if evidence.pairOneToOne && interchangeable(record, proven) { return .merge(txnId: closest(record, proven).txnId, score: PROVEN) }
            return .ask(txnId: closest(record, proven).txnId, score: PROVEN)
        }
        if let (c, s) = best.first {
            if s >= AUTO_MERGE {
                if best.count == 1 { return .merge(txnId: c.txnId, score: s) }
                // Count check: N rows and K live copies of one payment are paired one-to-one.
                let tied = best.map(\.0)
                if evidence.pairOneToOne && interchangeable(record, tied) && tied.allSatisfy({ nameSimilarity(record, $0, evidence) >= 0.8 }) {
                    return .merge(txnId: closest(record, tied).txnId, score: s)
                }
            }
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
            let me = AccountRules.Side(record)
            if record.source == .SMS, let c = candidates.first(where: { c in
                c.direction == record.direction.opposite && c.amountPaise == record.amountPaise &&
                    abs(c.timestamp - record.timestamp) <= LIVE_WINDOW_MS &&
                    !c.accounts.isEmpty && !c.accounts.contains(where: { book.same($0, acct) }) &&
                    !(book.isNotMine(acct) && c.accounts.allSatisfy(book.isNotMine)) &&
                    { let o = AccountRules.Side(id: c.txnId, c)
                      return record.direction == .DEBIT ? AccountRules.allowsTransfer(debit: me, credit: o, book: book)
                                                        : AccountRules.allowsTransfer(debit: o, credit: me, book: book) }()
            }) { return .ask(txnId: c.txnId, score: ASK, asTransfer: true) }
        }
        return .new
    }

    /// Which of several identical candidates a statement row (or a live copy of statement rows)
    /// takes doesn't matter: a statement on one side, live copies on the other, one account.
    private static func interchangeable(_ r: ParsedRecord, _ tied: [Candidate]) -> Bool {
        let accounts = tied[0].accounts
        if !tied.allSatisfy({ $0.accounts == accounts }) { return false }
        if r.source == .STATEMENT { return tied.allSatisfy { !$0.sources.contains(.STATEMENT) } }
        return tied.allSatisfy { $0.sources == [.STATEMENT] }
    }

    private static func closest(_ r: ParsedRecord, _ list: [Candidate]) -> Candidate {
        list.min { a, b in
            let x = abs(a.timestamp - r.timestamp), y = abs(b.timestamp - r.timestamp)
            return x != y ? x < y : a.txnId < b.txnId
        }!
    }

    private static func isLive(_ r: ParsedRecord) -> Bool { r.timeKnown && (r.source == .SMS || r.source == .NOTIFICATION) }

    /// Hard rules: false means `record` cannot be the same payment as `c`, whatever else agrees.
    static func mayBeSame(_ r: ParsedRecord, _ c: Candidate, normRef: String?, zone: TimeZone, book: AccountBook = .empty) -> Bool {
        ruledOut(r, c, normRef: normRef, zone: zone, book: book, firstOnly: true).isEmpty
    }

    /// The hard rules `record` breaks against `c` (none: they may be one payment).
    static func ruledOut(_ r: ParsedRecord, _ c: Candidate, normRef: String?, zone: TimeZone, book: AccountBook, firstOnly: Bool) -> [RuledOut] {
        var out: [RuledOut] = []
        /// True: stop here.
        func add(_ x: RuledOut) -> Bool { out.append(x); return firstOnly }
        if r.amountPaise != c.amountPaise, add(.amount) { return out }
        if r.direction != c.direction, add(.direction) { return out }
        // Two copies from the same feed can't be one payment (two SMS, two rows of one statement).
        // Different statement files (a PhonePe statement and a bank statement) are different feeds.
        if c.records.contains(where: { sameFeed($0, r) }), add(.sameFeed) { return out }
        // two different reference numbers of one kind mean two different payments
        if let nr = normRef, !c.refs.isEmpty, !c.refs.contains(nr), c.refs.contains(where: { RefFamily.conflicts(nr, $0) }), add(.reference) { return out }
        if let a = r.accountLast4, !c.accounts.isEmpty, !c.accounts.contains(where: { book.same($0, a) }), add(.account) { return out }
        // Exact times more than 30 minutes apart are two payments.
        if isLive(r) && c.records.contains(where: { isLive($0) && abs($0.timestamp - r.timestamp) > FAR_APART_MS }), add(.farApart) { return out }
        let dt = abs(r.timestamp - c.timestamp)
        if r.source == .STATEMENT || c.sources.contains(.STATEMENT) {
            if abs(dayOf(r.timestamp, zone) - dayOf(c.timestamp, zone)) > 1 { _ = add(.days) }
        } else if r.source == .ORDER || c.sources.contains(.ORDER) {
            if dt > 36 * 3_600_000 { _ = add(.orderWindow) }
        } else if dt > FAR_APART_MS && !out.contains(.farApart) { _ = add(.farApart) }
        return out
    }

    /// The user said these two merchants were different payments of this amount on this day.
    static func knownDifferent(_ r: ParsedRecord, _ c: Candidate, zone: TimeZone, evidence: DuplicateEvidence) -> Bool {
        guard !evidence.different.isEmpty, let n = r.counterparty else { return false }
        let days = [Int64(dayOf(r.timestamp, zone)), Int64(dayOf(c.timestamp, zone))]
        let k = evidence.aliases.key(n)
        return c.records.compactMap(\.counterparty).contains { other in
            guard let p = evidence.different[MerchantPair.Key(k, evidence.aliases.key(other))] else { return false }
            return p.amountPaise == r.amountPaise && days.contains(p.day)
        }
    }

    static func nameSimilarity(_ r: ParsedRecord, _ c: Candidate, _ evidence: DuplicateEvidence) -> Double {
        guard let n = r.counterparty else { return 0 }
        return c.records.compactMap(\.counterparty).map { evidence.aliases.similarity(n, $0, learned: evidence.learned) }.max() ?? 0
    }

    /// Nil when the pair is too weak to merge or ask about. Call after `mayBeSame`.
    static func score(_ r: ParsedRecord, _ c: Candidate, zone: TimeZone, book: AccountBook = .empty, evidence: DuplicateEvidence) -> Int? {
        let statementInvolved = r.source == .STATEMENT || c.sources.contains(.STATEMENT)
        let orderInvolved = r.source == .ORDER || c.sources.contains(.ORDER)
        let dt = abs(r.timestamp - c.timestamp)
        var score = 0
        if statementInvolved {
            score += dayOf(r.timestamp, zone) == dayOf(c.timestamp, zone) ? 50 : 40
        } else if orderInvolved {
            score += 50
        } else {
            if dt > LIVE_WINDOW_MS { return nil }
            score += 50
            if dt <= 2 * 60_000 { score += 15 }
        }
        if let a = r.accountLast4, c.accounts.contains(where: { book.same($0, a) }) { score += 15 }
        let nameSim = nameSimilarity(r, c, evidence)
        score += nameSim >= 0.8 ? 25 : (nameSim >= 0.5 ? 15 : 0)
        if orderInvolved && nameSim < 0.5 { return nil } // an order only links to a payment at the same shop
        // A statement row with the same amount on the same day is very likely the same payment,
        // but only auto-merge when something else agrees.
        if statementInvolved && score < AUTO_MERGE && r.counterparty == nil { score = max(score, ASK) }
        return score
    }

    /// Two stored transactions, `b` compared with `a` (the "Check for duplicates" scan).
    enum PairVerdict: Equatable {
        case distinct
        /// Balance-proven: may be merged without asking.
        case proven
        case suspect(score: Int)
    }

    static func compare(_ a: Candidate, _ b: Candidate, zone: TimeZone, book: AccountBook, evidence: DuplicateEvidence) -> PairVerdict {
        compareExplained(a, b, zone: zone, book: book, evidence: evidence, explain: false).verdict
    }

    /// `compare` with, for a `.distinct` pair, why. `explain`: collect every reason, not only the first.
    static func compareExplained(_ a: Candidate, _ b: Candidate, zone: TimeZone, book: AccountBook, evidence: DuplicateEvidence,
                                 explain: Bool = true) -> (verdict: PairVerdict, why: [RuledOut]) {
        if a.kind == .FAILED || b.kind == .FAILED || a.records.isEmpty || b.records.isEmpty { return (.distinct, [.failed]) }
        var same = false, chained = false, different = false, best = 0
        let sharedRef = !a.refs.isDisjoint(with: b.refs)
        for r in b.records {
            let nr = usableRef(r)
            // Every record of both sides has to be compatible.
            var no = ruledOut(r, a, normRef: nr, zone: zone, book: book, firstOnly: !explain)
            if !no.isEmpty && !explain { return (.distinct, no) }
            var direct = BalanceEvidence.direct(r, a, book: book)
            if direct == .two { return (.distinct, no + [.balanceTwo]) }
            if !no.isEmpty {
                if evidence.chain(r, a) == .two { no.append(.balanceTwo) }
                return (.distinct, no)
            }
            if direct == .same && evidence.reversedBetween(r, a) { direct = .unknown }
            if direct == .same { same = true; continue }
            switch evidence.chain(r, a) {
            case .two: return (.distinct, [.balanceTwo])
            case .same: chained = true
            case .unknown: break
            }
            if knownDifferent(r, a, zone: zone, evidence: evidence) { different = true }
            best = max(best, score(r, a, zone: zone, book: book, evidence: evidence) ?? 0)
        }
        if same { return (.proven, []) }
        if sharedRef { return (.suspect(score: PROVEN), []) }
        if different { return (.distinct, [.saidDifferent]) }
        if chained { return (.suspect(score: max(best, AUTO_MERGE)), []) }
        if best >= ASK { return (.suspect(score: best), []) }
        let named = a.records.contains { $0.counterparty != nil } && b.records.contains { $0.counterparty != nil }
        let unlike = named && b.records.allSatisfy { nameSimilarity($0, a, evidence) < 0.5 }
        return (.distinct, [unlike ? .differentMerchant : .notEnough])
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
