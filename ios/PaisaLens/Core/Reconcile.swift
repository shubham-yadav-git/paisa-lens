import Foundation

// Reconciliation (docs/specs/reconciliation.md): does what the app has for an account and period
// match the bank? Pure: the repository hands over transactions, records, balance observations,
// open reviews and the statement's figures; the report lists transaction ids per section.

/// An inclusive range of local days (epoch days).
struct ReconPeriod: Hashable, Codable {
    var fromDay: Int64
    var toDay: Int64

    func contains(_ day: Int64) -> Bool { day >= fromDay && day <= toDay }
    func contains(ms: Int64, zone: TimeZone) -> Bool { contains(EpochDay.from(ms: ms, zone: zone)) }

    /// The last full calendar month before `now`.
    static func lastFullMonth(now: Int64 = Clock.nowMs(), zone: TimeZone = .current) -> ReconPeriod {
        month(YearMonth.of(now, zone).minus(1), zone: zone)
    }

    static func month(_ m: YearMonth, zone: TimeZone = .current) -> ReconPeriod {
        let a = EpochDay.of(year: m.year, month: m.month, day: 1)
        let n = m.plus(1)
        return ReconPeriod(fromDay: a, toDay: EpochDay.of(year: n.year, month: n.month, day: 1) - 1)
    }
}

/// A row of `statement_imports`: what a statement said, kept so its report can be reopened.
struct StatementImport: Equatable, Identifiable {
    var id: Int64
    var accountKey: String?
    var fileName: String
    var fromDay: Int64?
    var toDay: Int64?
    var openingPaise: Int64?
    var closingPaise: Int64?
    var rows: Int
    var skipped: Int
    /// Raw text of the rows the parser couldn't read (capped).
    var skippedLines: [String] = []
    var importedAt: Int64

    static let SKIPPED_MAX = 50
    static let LINE_MAX = 300

    var period: ReconPeriod? { fromDay.flatMap { f in toDay.map { ReconPeriod(fromDay: f, toDay: $0) } } }

    /// The `skippedText` column / backup value: a JSON array of strings.
    var skippedText: String {
        let lines = Array(skippedLines.prefix(Self.SKIPPED_MAX)).map { String($0.prefix(Self.LINE_MAX)) }
        guard let d = try? JSONSerialization.data(withJSONObject: lines), let s = String(data: d, encoding: .utf8) else { return "[]" }
        return s
    }

    static func lines(fromSkippedText s: String?) -> [String] {
        guard let s, let d = s.data(using: .utf8), let a = try? JSONSerialization.jsonObject(with: d) as? [Any] else { return [] }
        return a.compactMap { $0 as? String }
    }

    static func capped(_ lines: [String]) -> [String] {
        Array(lines.prefix(SKIPPED_MAX)).map { String($0.prefix(LINE_MAX)) }
    }
}

/// A row of `reconciliations`: "Reconciled ✓ through <day>".
struct Reconciliation: Equatable, Hashable {
    var accountKey: String
    var throughDay: Int64
    var closingPaise: Int64?
    var createdAt: Int64
}

/// One balance a bank message or statement row reported, after the transaction it belongs to.
struct BalanceObservation: Equatable {
    let txnId: Int64
    /// The transaction's timestamp (orders observations and transactions alike).
    let timestamp: Int64
    let balancePaise: Int64
}

/// The account being reconciled: its key and every last4 that rolls up into it (linked cards).
struct ReconScope: Equatable {
    let key: String
    let members: Set<String>

    init(key: String, members: Set<String>) {
        self.key = key
        self.members = members.union([AccountKeys.last4(key)])
    }

    init(key: String, book: AccountBook) {
        self.init(key: key, members: book.members(of: AccountKeys.last4(key)))
    }

    func contains(_ last4: String?) -> Bool {
        guard let l = last4, !l.isEmpty else { return false }
        return members.contains { $0 == l || AccountBook.suffixEqual($0, l) }
    }
}

enum Reconcile {
    static let ADJUSTMENT_NOTE = "Reconciliation adjustment"
    /// Statement and message dates further apart than this are a mismatch.
    static let MAX_DAY_DRIFT: Int64 = 1

    struct StatementCheck: Equatable {
        let fileName: String
        let period: ReconPeriod
        let openingPaise: Int64
        let closingPaise: Int64
        let creditsPaise: Int64
        let debitsPaise: Int64
        let rows: Int
        /// closing − (opening + credits − debits). Non-zero: rows were skipped or misread.
        var differencePaise: Int64 { closingPaise - (openingPaise + creditsPaise - debitsPaise) }
    }

    struct Gap: Equatable {
        let from: BalanceObservation
        let to: BalanceObservation
        /// Balance change between the two observations minus the transactions between them.
        let differencePaise: Int64
        /// Transactions between them, plus one on either side.
        let txnIds: [Int64]
    }

    struct ChainCheck: Equatable {
        let first: BalanceObservation
        let last: BalanceObservation
        let creditsPaise: Int64
        let debitsPaise: Int64
        let observations: Int
        let gap: Gap?
        /// (last − first) − (credits − debits): money the transactions don't explain.
        var differencePaise: Int64 { (last.balancePaise - first.balancePaise) - (creditsPaise - debitsPaise) }
    }

    struct Mismatch: Equatable {
        let txnId: Int64
        let statementPaise: Int64
        let otherPaise: Int64
        let dayDrift: Int64
        var amountDiffers: Bool { statementPaise != otherPaise }
    }

    struct Report: Equatable {
        let scope: ReconScope
        let period: ReconPeriod
        let statement: StatementImport?
        /// 1. From the statement's printed figures (nil without a statement or its figures).
        let statementCheck: StatementCheck?
        /// 1. From the app's balance observations (nil with fewer than two).
        let chainCheck: ChainCheck?
        /// Skipped statement rows (raw text).
        let skippedLines: [String]
        /// 2. On the statement, not in the app before the import (informational).
        let statementOnly: [Int64]
        /// 3. In the app, not on the statement (nil: no statement for the period).
        let notOnStatement: [Int64]?
        /// 4. Statement row merged with a message of another amount or date.
        let mismatches: [Mismatch]
        /// 5. Open "same payment?" questions (review ids).
        let duplicateReviews: [Int64]
        /// Items the user kept explicitly (left out of 3 and 4).
        let keptCount: Int

        var balanceDifferencePaise: Int64 { statementCheck?.differencePaise ?? chainCheck?.differencePaise ?? 0 }
        var hasBalanceCheck: Bool { statementCheck != nil || chainCheck != nil }

        /// Sections 1, 3, 4 and 5 are clean (2 is informational).
        var isClean: Bool {
            (statementCheck?.differencePaise ?? 0) == 0 && (chainCheck?.differencePaise ?? 0) == 0
                && (notOnStatement ?? []).isEmpty && mismatches.isEmpty && duplicateReviews.isEmpty
        }

        /// The day a "Reconciled ✓" mark covers.
        var throughDay: Int64 { period.toDay }
        var closingPaise: Int64? { statementCheck?.closingPaise ?? statement?.closingPaise ?? chainCheck?.last.balancePaise }
    }

    static func signed(_ amount: Int64, _ d: Direction) -> Int64 { d == .CREDIT ? amount : -amount }

    /// A manual adjustment added by "Accept difference".
    static func isAdjustment(_ records: [ParsedRecord]) -> Bool {
        records.contains { $0.source == .MANUAL && $0.raw.hasPrefix(ADJUSTMENT_NOTE) }
    }

    /// Balances messages reported for the scope's accounts, one per transaction (its latest). Live
    /// messages first; statement running balances only when there are fewer than two live ones
    /// (statement rows all sit at noon, so the two aren't interleaved). Credit-card "balances" are
    /// limits and never count.
    static func observations(txns: [TxnEntity], records: (Int64) -> [ParsedRecord], scope: ReconScope,
                             creditCards: Set<String> = []) -> [BalanceObservation] {
        func collect(_ statement: Bool) -> [BalanceObservation] {
            var out: [BalanceObservation] = []
            for t in txns where scope.contains(t.accountLast4) {
                let recs = records(t.id).filter { r in
                    guard let _ = r.balancePaise, (r.source == .STATEMENT) == statement, scope.contains(r.accountLast4) else { return false }
                    if r.channel == .CARD, let l = r.accountLast4, creditCards.contains(l) { return false }
                    return true
                }
                guard let r = recs.max(by: { $0.timestamp < $1.timestamp }), let b = r.balancePaise else { continue }
                out.append(BalanceObservation(txnId: t.id, timestamp: t.timestamp, balancePaise: b))
            }
            return out.sorted { ($0.timestamp, $0.txnId) < ($1.timestamp, $1.txnId) }
        }
        let live = collect(false)
        if live.count >= 2 { return live }
        let stmt = collect(true)
        return stmt.count >= 2 ? stmt : live
    }

    /// The report. `kept`: record hashes of transactions the user kept explicitly.
    static func report(scope: ReconScope, period: ReconPeriod, txns: [TxnEntity], records: (Int64) -> [ParsedRecord],
                       balances: [BalanceObservation], reviews: [ReviewEntity], statement: StatementImport?,
                       kept: Set<String> = [], zone: TimeZone = .current) -> Report {
        func day(_ ms: Int64) -> Int64 { EpochDay.from(ms: ms, zone: zone) }
        let inScope = txns.filter { scope.contains($0.accountLast4) }
            .sorted { ($0.timestamp, $0.id) < ($1.timestamp, $1.id) }
        var recs: [Int64: [ParsedRecord]] = [:]
        for t in inScope { recs[t.id] = records(t.id) }
        func isKept(_ id: Int64) -> Bool { (recs[id] ?? []).contains { kept.contains($0.rawHash) } }
        func stmtRecord(_ id: Int64) -> ParsedRecord? { (recs[id] ?? []).first { $0.source == .STATEMENT } }

        // 1a. Statement figures vs the rows the app holds for the statement's days.
        let sPeriod = statement?.period
        var statementCheck: StatementCheck? = nil
        if let s = statement, let sp = sPeriod, let o = s.openingPaise, let c = s.closingPaise {
            var credits: Int64 = 0, debits: Int64 = 0, rows = 0
            for t in inScope {
                let r: (Int64, Direction)?
                if let sr = stmtRecord(t.id), sp.contains(day(sr.timestamp)) { r = (sr.amountPaise, sr.direction) }
                else if isAdjustment(recs[t.id] ?? []), sp.contains(day(t.timestamp)) { r = (t.amountPaise, t.direction) }
                else { r = nil }
                guard let (a, d) = r else { continue }
                rows += 1
                if d == .CREDIT { credits += a } else { debits += a }
            }
            statementCheck = StatementCheck(fileName: s.fileName, period: sp, openingPaise: o, closingPaise: c,
                                            creditsPaise: credits, debitsPaise: debits, rows: rows)
        }

        // 1b. The balance chain from bank messages (only without a statement check).
        var chainCheck: ChainCheck? = nil
        let obs = balances.filter { period.contains(day($0.timestamp)) }
        if statementCheck == nil, obs.count >= 2 {
            let moving = inScope.filter { $0.kind != .FAILED }
            func key(_ t: TxnEntity) -> (Int64, Int64) { (t.timestamp, t.id) }
            func key(_ o: BalanceObservation) -> (Int64, Int64) { (o.timestamp, o.txnId) }
            func between(_ a: BalanceObservation, _ b: BalanceObservation) -> [TxnEntity] {
                moving.filter { key($0) > key(a) && key($0) <= key(b) }
            }
            var credits: Int64 = 0, debits: Int64 = 0
            for t in between(obs[0], obs[obs.count - 1]) { if t.direction == .CREDIT { credits += t.amountPaise } else { debits += t.amountPaise } }
            // Drift after each observation; the gap starts at the last point where it was zero.
            var drift: [Int64] = [0]
            for i in 1..<obs.count {
                let step = (obs[i].balancePaise - obs[i - 1].balancePaise) - between(obs[i - 1], obs[i]).reduce(Int64(0)) { $0 + signed($1.amountPaise, $1.direction) }
                drift.append(drift[i - 1] + step)
            }
            var gap: Gap? = nil
            if drift.last != 0, let k = drift.lastIndex(of: 0), k + 1 < obs.count {
                let a = obs[k], b = obs[k + 1]
                var ids = between(a, b).map(\.id)
                if let before = inScope.last(where: { key($0) <= key(a) }) { ids.insert(before.id, at: 0) }
                if let after = inScope.first(where: { key($0) > key(b) }) { ids.append(after.id) }
                gap = Gap(from: a, to: b, differencePaise: drift[k + 1] - drift[k], txnIds: ids)
            }
            chainCheck = ChainCheck(first: obs[0], last: obs[obs.count - 1], creditsPaise: credits, debitsPaise: debits,
                                    observations: obs.count, gap: gap)
        }

        // 2. and 3. need a statement for (part of) the period.
        var statementOnly: [Int64] = []
        var notOnStatement: [Int64]? = nil
        var keptCount = 0
        if let sp = sPeriod {
            var missing: [Int64] = []
            for t in inScope where sp.contains(day(t.timestamp)) {
                let rs = recs[t.id] ?? []
                if !rs.isEmpty && rs.allSatisfy({ $0.source == .STATEMENT }) { statementOnly.append(t.id); continue }
                if rs.contains(where: { $0.source == .STATEMENT }) || isAdjustment(rs) { continue }
                if t.kind == .FAILED || t.excluded { continue }
                if isKept(t.id) { keptCount += 1; continue }
                missing.append(t.id)
            }
            notOnStatement = missing
        }

        // 4. A statement row merged with a message of another amount, or dates far apart.
        var mismatches: [Mismatch] = []
        for t in inScope where period.contains(day(t.timestamp)) || (sPeriod?.contains(day(t.timestamp)) ?? false) {
            let rs = recs[t.id] ?? []
            guard let s = rs.first(where: { $0.source == .STATEMENT }) else { continue }
            for o in rs where o.source != .STATEMENT && o.source != .MANUAL {
                let drift = abs(day(s.timestamp) - day(o.timestamp))
                if o.amountPaise != s.amountPaise || drift > MAX_DAY_DRIFT {
                    if isKept(t.id) { keptCount += 1 } else {
                        mismatches.append(Mismatch(txnId: t.id, statementPaise: s.amountPaise, otherPaise: o.amountPaise, dayDrift: drift))
                    }
                    break
                }
            }
        }

        // 5. Open duplicate questions touching the account in the period.
        let ids = Set(inScope.filter { period.contains(day($0.timestamp)) || (sPeriod?.contains(day($0.timestamp)) ?? false) }.map(\.id))
        let dupes = reviews.filter { !$0.resolved && (ids.contains($0.txnId) || ids.contains($0.otherTxnId)) }.map(\.id).sorted()

        return Report(scope: scope, period: period, statement: statement, statementCheck: statementCheck, chainCheck: chainCheck,
                      skippedLines: statement?.skippedLines ?? [], statementOnly: statementOnly, notOnStatement: notOnStatement,
                      mismatches: mismatches, duplicateReviews: dupes, keptCount: keptCount)
    }

    /// The statement's opening and closing balance from its running balances: rows in file order,
    /// oldest-first or newest-first (whichever the dates or the balance chain say).
    static func balanceEnds(_ rows: [ParsedRecord]) -> (opening: Int64, closing: Int64)? {
        let withBal = rows.filter { $0.balancePaise != nil }
        guard let first = withBal.first, let last = withBal.last else { return nil }
        var newestFirst: Bool
        if first.timestamp != last.timestamp {
            newestFirst = first.timestamp > last.timestamp
        } else {
            var fwd = 0, back = 0
            for i in 1..<max(withBal.count, 1) {
                let a = withBal[i - 1], b = withBal[i]
                if b.balancePaise! == a.balancePaise! + signed(b.amountPaise, b.direction) { fwd += 1 }
                if a.balancePaise! == b.balancePaise! + signed(a.amountPaise, a.direction) { back += 1 }
            }
            newestFirst = back > fwd
        }
        let oldest = newestFirst ? last : first, newest = newestFirst ? first : last
        return (oldest.balancePaise! - signed(oldest.amountPaise, oldest.direction), newest.balancePaise!)
    }
}

/// What a reconciliation report is for (navigation value).
struct ReconRequest: Hashable {
    var accountKey: String
    var period: ReconPeriod
    var statementId: Int64?
}
