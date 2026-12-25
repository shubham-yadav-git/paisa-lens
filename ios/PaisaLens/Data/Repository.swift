import Foundation
import Combine

/// All writes go through here so the matcher always sees a consistent store. Port of Repository.kt.
/// Everything runs on the main actor: the data set is small and this serialises concurrent
/// Shortcut runs, so two automations firing for one SMS produce one transaction.
@MainActor
final class Repository: ObservableObject {

    enum Outcome: String { case ADDED, MERGED, LINKED, ASKED, DUPLICATE }

    @Published private(set) var version = 0

    private(set) var txns: [Int64: TxnEntity] = [:]
    private(set) var records: [Int64: RecordEntity] = [:]
    private(set) var reviews: [Int64: ReviewEntity] = [:]
    private(set) var unparsed: [Int64: UnparsedEntity] = [:]
    private(set) var overrides: [String: Category] = [:]
    private(set) var budgets: [String: Int64] = [:]
    private(set) var cardEvents: [Int64: CardEvent] = [:]
    /// "Skip this time", "Not a regular bill", hidden accounts and cards, by key.
    private(set) var dismissals: [String: Dismissal] = [:]
    /// Tombstones: rawHash of every deleted record → deletedAt. Ingest skips these.
    private(set) var deletedHashes: [String: Int64] = [:]
    /// Accounts the user edited or added, by key ("acct:<last4>"). Auto-detected ones aren't stored.
    private(set) var accountRows: [String: AccountRow] = [:]
    /// The user's own names and UPI IDs, by value.
    private(set) var selfIds: [String: SelfId] = [:]
    /// "Reconciled ✓ through <day>" marks, by `Self.reconId(accountKey, throughDay)`.
    private(set) var reconciliations: [String: Reconciliation] = [:]
    /// What each imported statement said (reconciliation report), by id.
    private(set) var statementImports: [Int64: StatementImport] = [:]
    /// Record hashes of transactions the user kept in a reconciliation report.
    private(set) var reconKept: Set<String> = []
    /// Account key → the day of a mark a later change cleared (the "small note").
    private(set) var reconCleared: [String: Int64] = [:]
    /// rawHash → createdAt of records added from an on-device AI reading (the "AI" badge).
    private(set) var aiRecords: [String: Int64] = [:]
    /// Merchant pairs the user's answers taught (same or different), by sorted keys.
    private(set) var merchantPairs: [MerchantPair.Key: MerchantPair] = [:]
    /// Why records were combined, by the joined record's rawHash.
    private(set) var mergeReasons: [String: MergeReason] = [:]

    private var store: SQLiteStore?
    let zone: TimeZone

    /// `store == nil` keeps everything in memory (tests, demo screenshots).
    init(store: SQLiteStore?, zone: TimeZone = .current) throws {
        self.store = store
        self.zone = zone
        try load()
    }

    var isOpen: Bool { store != nil }

    private func load() throws {
        guard let s = store else { return }
        txns = Dictionary(uniqueKeysWithValues: try s.all("txn", as: TxnEntity.self).map { ($0.id, $0) })
        records = Dictionary(uniqueKeysWithValues: try s.all("record", as: RecordEntity.self).map { ($0.id, $0) })
        reviews = Dictionary(uniqueKeysWithValues: try s.all("review", as: ReviewEntity.self).map { ($0.id, $0) })
        rebuildIndexes()
        unparsed = Dictionary(uniqueKeysWithValues: try s.all("unparsed", as: UnparsedEntity.self).map { ($0.id, $0) })
        overrides = try s.value("overrides", as: [String: Category].self) ?? [:]
        budgets = try s.value("budgets", as: [String: Int64].self) ?? [:]
        cardEvents = Dictionary(uniqueKeysWithValues: try s.allCardEvents().map { ($0.id, $0) })
        deletedHashes = try s.allDeletedHashes()
        accountRows = Dictionary(uniqueKeysWithValues: try s.allAccounts().map { ($0.key, $0) })
        selfIds = Dictionary(uniqueKeysWithValues: try s.allSelfIds().map { ($0.value, $0) })
        reconciliations = Dictionary(try s.allReconciliations().map { (Self.reconId($0.accountKey, $0.throughDay), $0) }, uniquingKeysWith: { a, _ in a })
        statementImports = Dictionary(uniqueKeysWithValues: try s.allStatementImports().map { ($0.id, $0) })
        reconKept = Set(try s.value(Self.RECON_KEPT_KEY, as: [String].self) ?? [])
        reconCleared = try s.value(Self.RECON_CLEARED_KEY, as: [String: Int64].self) ?? [:]
        aiRecords = try s.allAIRecords()
        merchantPairs = Dictionary(try s.allMerchantPairs().map { ($0.key, $0) }, uniquingKeysWith: { a, _ in a })
        mergeReasons = Dictionary(try s.allMergeReasons().map { ($0.recordHash, $0) }, uniquingKeysWith: { a, _ in a })
        bookCache = nil
        let today = EpochDay.from(ms: Clock.nowMs(), zone: zone)
        dismissals = [:]
        for d in try s.allDismissals() {
            // Expired "Skip this time" rows are pruned.
            if d.isActive(today: today) { dismissals[d.key] = d } else { try s.deleteDismissal(d.key) }
        }
        version += 1
        // Data from before the account rules existed gets them applied once.
        if (try s.value(Self.RULES_KEY, as: Int.self) ?? 0) < Self.RULES_VERSION {
            write { _ = applyRulesLocked(scope: nil); dirtyRulesVersion = true }
        }
    }

    static let RULES_KEY = "accountRulesVersion"
    static let RECON_KEPT_KEY = "reconKept"
    static let RECON_CLEARED_KEY = "reconCleared"
    static let RULES_VERSION = 2

    /// Called when protected data goes away (phone locked): drop the file handle, keep memory.
    func detachStore() { store?.close(); store = nil }

    func attach(_ s: SQLiteStore) throws { store = s; try load() }

    // MARK: change tracking

    private var dirtyTxn = Set<Int64>(), dirtyRec = Set<Int64>(), dirtyRev = Set<Int64>(), dirtyUnp = Set<Int64>(), dirtyCard = Set<Int64>()
    private var deletedTxn = Set<Int64>()
    private var dirtyDismissal = Set<String>(), dirtyDeletedHash = Set<String>()
    private var dirtyKV = false
    private var dirtyAccount = Set<String>(), dirtySelfId = Set<String>()
    private var dirtyRulesVersion = false
    /// Marks touched (value before or after, so a removed one can be deleted), statement imports.
    private var dirtyRecon: [String: Reconciliation] = [:], dirtyStmt = Set<Int64>(), dirtyReconKV = false
    private var dirtyAI = Set<String>()
    private var dirtyPairs = Set<MerchantPair.Key>()
    private var dirtyReasons = Set<String>()
    /// (last4, day) of transactions whose money changed while marks exist: cleared at the end of the write.
    private var reconTouched: [(String, Int64)] = []
    /// Ids handed out this session never go below these, so a deleted id isn't reused before Undo.
    private var txnFloor: Int64 = 0, recFloor: Int64 = 0, revFloor: Int64 = 0
    /// Bumped by restore and wipe; an undo token from before is void.
    private var generation = 0

    private func putTxn(_ t: TxnEntity) {
        let old = txns[t.id]
        if let old { unindexTxn(old) }
        txns[t.id] = t; indexTxn(t); dirtyTxn.insert(t.id)
        if !reconciliations.isEmpty { noteReconChange(old, t) }
    }
    private func putRec(_ r: RecordEntity) {
        if let old = records[r.id] { unindexRec(old) }
        records[r.id] = r; indexRec(r); dirtyRec.insert(r.id)
    }
    private func removeRec(_ id: Int64) {
        if let old = records[id] { unindexRec(old) }
        records[id] = nil; dirtyRec.insert(id)
    }
    private func putRev(_ r: ReviewEntity) { reviews[r.id] = r; maxRevId = max(maxRevId, r.id); dirtyRev.insert(r.id) }
    private func removeRev(_ id: Int64) { reviews[id] = nil; dirtyRev.insert(id) }
    private func deleteTxn(_ id: Int64) {
        if let old = txns[id] {
            unindexTxn(old)
            if !reconciliations.isEmpty { noteReconChange(old, nil) }
        }
        txns[id] = nil; deletedTxn.insert(id)
    }

    // MARK: reconciliation marks (docs/specs/reconciliation.md §6)

    static func reconId(_ accountKey: String, _ day: Int64) -> String { "\(accountKey)|\(day)" }

    /// Only what moves money counts: account, amount, direction, day, failed or not, existence.
    /// A category, note or same-day time change leaves the mark alone.
    private func noteReconChange(_ old: TxnEntity?, _ new: TxnEntity?) {
        func day(_ t: TxnEntity) -> Int64 { EpochDay.from(ms: t.timestamp, zone: zone) }
        if let o = old, let n = new {
            if o.accountLast4 == n.accountLast4 && o.amountPaise == n.amountPaise && o.direction == n.direction
                && day(o) == day(n) && (o.kind == .FAILED) == (n.kind == .FAILED) { return }
        }
        for t in [old, new].compactMap({ $0 }) { if let l = t.accountLast4, !l.isEmpty { reconTouched.append((l, day(t))) } }
    }

    private func clearTouchedMarks() {
        if reconTouched.isEmpty { return }
        let touched = reconTouched
        reconTouched = []
        guard !reconciliations.isEmpty else { return }
        let b = book
        for (id, r) in reconciliations {
            let scope = ReconScope(key: r.accountKey, book: b)
            guard touched.contains(where: { r.throughDay >= $0.1 && scope.contains($0.0) }) else { continue }
            reconciliations[id] = nil; dirtyRecon[id] = r
            reconCleared[r.accountKey] = max(reconCleared[r.accountKey] ?? 0, r.throughDay); dirtyReconKV = true
        }
    }

    // MARK: lookup indexes
    // Ingest used to scan every transaction and record several times per message, so importing
    // grew with the square of the history. These indexes are kept in step by the put/remove helpers
    // above and rebuilt whenever the dictionaries are replaced wholesale (load, restore, wipe).
    private var recIdsByTxn: [Int64: Set<Int64>] = [:]
    private var recHashCount: [String: Int] = [:]
    private var txnIdsByRecRef: [String: [Int64: Int]] = [:]   // record ref → txnId → record count
    private var txnIdsByAmount: [Int64: Set<Int64>] = [:]
    private var smsRecIdsByText: [String: Set<Int64>] = [:]
    /// Records that report a balance with a known time, by last4 (the balance chain).
    private var balanceRecIds: [String: Set<Int64>] = [:]
    /// Transactions by 24 h slice of their timestamp, to walk the movements between two balances.
    private var txnIdsBySlice: [Int64: Set<Int64>] = [:]
    private static func slice(_ ms: Int64) -> Int64 { ms / 86_400_000 }
    private var maxTxnId: Int64 = 0, maxRecId: Int64 = 0, maxRevId: Int64 = 0
    /// What records say about each last4 (auto-detected accounts), kept in step like the rest.
    private(set) var accountStats: [String: AccountStats] = [:]

    private func indexTxn(_ t: TxnEntity) {
        txnIdsByAmount[t.amountPaise, default: []].insert(t.id)
        txnIdsBySlice[Self.slice(t.timestamp), default: []].insert(t.id)
        maxTxnId = max(maxTxnId, t.id)
    }
    private func unindexTxn(_ t: TxnEntity) {
        txnIdsByAmount[t.amountPaise]?.remove(t.id)
        if txnIdsByAmount[t.amountPaise]?.isEmpty == true { txnIdsByAmount[t.amountPaise] = nil }
        txnIdsBySlice[Self.slice(t.timestamp)]?.remove(t.id)
        if txnIdsBySlice[Self.slice(t.timestamp)]?.isEmpty == true { txnIdsBySlice[Self.slice(t.timestamp)] = nil }
    }
    private func indexRec(_ r: RecordEntity) {
        recIdsByTxn[r.txnId, default: []].insert(r.id)
        recHashCount[r.p.rawHash, default: 0] += 1
        if let ref = r.p.ref { txnIdsByRecRef[ref, default: [:]][r.txnId, default: 0] += 1 }
        if r.p.source == .SMS { smsRecIdsByText[r.p.raw.collapseSpaces(), default: []].insert(r.id) }
        if let l = Self.balanceLast4(r.p) { balanceRecIds[l, default: []].insert(r.id) }
        maxRecId = max(maxRecId, r.id)
        observeAccount(r.p, sign: 1)
    }
    private static func balanceLast4(_ p: ParsedRecord) -> String? {
        p.balancePaise != nil && p.timeKnown && p.accountLast4?.isEmpty == false ? p.accountLast4 : nil
    }
    private func observeAccount(_ p: ParsedRecord, sign: Int) {
        guard let l4 = p.accountLast4, !l4.isEmpty else { return }
        var st = accountStats[l4] ?? AccountStats()
        let before: AccountType? = st.records > 0 ? AccountBook.guess(st, creditCard: false) : nil
        st.observe(p, sign: sign)
        let after: AccountType? = st.records > 0 ? AccountBook.guess(st, creditCard: false) : nil
        accountStats[l4] = st.records > 0 ? st : nil
        // A new account or a changed type guess changes the rules; bank counts only change names.
        if before != after { bookCache = nil; rulesStale = true }
    }
    private func unindexRec(_ r: RecordEntity) {
        recIdsByTxn[r.txnId]?.remove(r.id)
        if recIdsByTxn[r.txnId]?.isEmpty == true { recIdsByTxn[r.txnId] = nil }
        if let c = recHashCount[r.p.rawHash] { recHashCount[r.p.rawHash] = c > 1 ? c - 1 : nil }
        if let ref = r.p.ref, let c = txnIdsByRecRef[ref]?[r.txnId] {
            txnIdsByRecRef[ref]?[r.txnId] = c > 1 ? c - 1 : nil
            if txnIdsByRecRef[ref]?.isEmpty == true { txnIdsByRecRef[ref] = nil }
        }
        if r.p.source == .SMS {
            let k = r.p.raw.collapseSpaces()
            smsRecIdsByText[k]?.remove(r.id)
            if smsRecIdsByText[k]?.isEmpty == true { smsRecIdsByText[k] = nil }
        }
        if let l = Self.balanceLast4(r.p) {
            balanceRecIds[l]?.remove(r.id)
            if balanceRecIds[l]?.isEmpty == true { balanceRecIds[l] = nil }
        }
        observeAccount(r.p, sign: -1)
    }
    private func rebuildIndexes() {
        recIdsByTxn = [:]; recHashCount = [:]; txnIdsByRecRef = [:]; txnIdsByAmount = [:]; txnIdsBySlice = [:]; smsRecIdsByText = [:]
        accountStats = [:]; balanceRecIds = [:]; bookCache = nil
        maxTxnId = 0; maxRecId = 0; maxRevId = reviews.keys.max() ?? 0
        for t in txns.values { indexTxn(t) }
        for r in records.values { indexRec(r) }
    }

    #if DEBUG
    /// Tests: a database from before merge reasons were recorded.
    func forgetMergeReasons() { write { for h in Array(mergeReasons.keys) { removeReason(h) } } }

    /// Tests: the indexes agree with a full scan.
    func indexesConsistent() -> Bool {
        var byTxn: [Int64: Set<Int64>] = [:], hashes: [String: Int] = [:], byAmount: [Int64: Set<Int64>] = [:]
        for r in records.values { byTxn[r.txnId, default: []].insert(r.id); hashes[r.p.rawHash, default: 0] += 1 }
        for t in txns.values { byAmount[t.amountPaise, default: []].insert(t.id) }
        var stats: [String: AccountStats] = [:]
        for r in records.values { if let l = r.p.accountLast4, !l.isEmpty { stats[l, default: AccountStats()].observe(r.p) } }
        var slices: [Int64: Set<Int64>] = [:]
        for t in txns.values { slices[Self.slice(t.timestamp), default: []].insert(t.id) }
        if slices != txnIdsBySlice { return false }
        var balances: [String: Set<Int64>] = [:]
        for r in records.values { if let l = Self.balanceLast4(r.p) { balances[l, default: []].insert(r.id) } }
        return balances == balanceRecIds && byTxn == recIdsByTxn && hashes == recHashCount && byAmount == txnIdsByAmount && stats == accountStats
    }
    #endif

    /// Runs `body` and persists everything it touched in one SQLite transaction.
    private func write<T>(_ body: () -> T) -> T {
        writing += 1
        let result = body()
        clearTouchedMarks()
        writing -= 1
        if let s = store {
            do {
                try s.transaction {
                    for id in dirtyTxn { if let t = txns[id] { try s.put("txn", id: id, t) } }
                    for id in deletedTxn where txns[id] == nil { try s.delete("txn", id: id) }
                    for id in dirtyRec { if let r = records[id] { try s.put("record", id: id, r) } else { try s.delete("record", id: id) } }
                    for id in dirtyRev { if let r = reviews[id] { try s.put("review", id: id, r) } else { try s.delete("review", id: id) } }
                    for id in dirtyUnp { if let u = unparsed[id] { try s.put("unparsed", id: id, u) } }
                    for id in dirtyCard { if let e = cardEvents[id] { try s.putCardEvent(e) } }
                    for k in dirtyDismissal { if let d = dismissals[k] { try s.putDismissal(d) } else { try s.deleteDismissal(k) } }
                    for h in dirtyDeletedHash { if let t = deletedHashes[h] { try s.putDeletedHash(h, deletedAt: t) } else { try s.deleteDeletedHash(h) } }
                    if dirtyKV { try s.setValue("overrides", overrides); try s.setValue("budgets", budgets) }
                    for k in dirtyAccount { if let a = accountRows[k] { try s.putAccount(a) } else { try s.deleteAccount(k) } }
                    for v in dirtySelfId { if let x = selfIds[v] { try s.putSelfId(x) } else { try s.deleteSelfId(v) } }
                    if dirtyRulesVersion { try s.setValue(Self.RULES_KEY, Self.RULES_VERSION) }
                    for (id, r) in dirtyRecon {
                        if let cur = reconciliations[id] { try s.putReconciliation(cur) } else { try s.deleteReconciliation(accountKey: r.accountKey, throughDay: r.throughDay) }
                    }
                    for id in dirtyStmt { if let x = statementImports[id] { try s.putStatementImport(x) } else { try s.deleteStatementImport(id) } }
                    for h in dirtyAI { if let t = aiRecords[h] { try s.putAIRecord(h, createdAt: t) } else { try s.deleteAIRecord(h) } }
                    for k in dirtyPairs { if let p = merchantPairs[k] { try s.putMerchantPair(p) } else { try s.deleteMerchantPair(k) } }
                    for h in dirtyReasons { if let x = mergeReasons[h] { try s.putMergeReason(x) } else { try s.deleteMergeReason(h) } }
                    if dirtyReconKV { try s.setValue(Self.RECON_KEPT_KEY, reconKept.sorted()); try s.setValue(Self.RECON_CLEARED_KEY, reconCleared) }
                }
            } catch {
                NSLog("PaisaLens: write failed: \(error.localizedDescription)")
            }
        }
        dirtyTxn = []; dirtyRec = []; dirtyRev = []; dirtyUnp = []; dirtyCard = []; deletedTxn = []; dirtyKV = false
        dirtyDismissal = []; dirtyDeletedHash = []; dirtyAccount = []; dirtySelfId = []; dirtyRulesVersion = false
        dirtyRecon = [:]; dirtyStmt = []; dirtyReconKV = false; dirtyAI = []; dirtyPairs = []; dirtyReasons = []
        // Names (most frequent bank) may have changed; the book is rebuilt on next use.
        bookCache = nil
        version += 1
        return result
    }

    private func nextId<V>(_ d: [Int64: V], floor: Int64 = 0) -> Int64 { max(d.keys.max() ?? 0, floor) + 1 }

    // MARK: queries

    // MARK: derived-data cache
    // Screens recompute whole-history analysis in their bodies, and SwiftUI redraws often (toasts,
    // month switches, launch). Results are kept until the data changes (`version`) or the day
    // rolls over. Never cached mid-write, when the data is half-changed.
    private var writing = 0
    private var memo: [String: (key: [AnyHashable], value: Any)] = [:]

    func cached<T>(_ name: String, _ extra: AnyHashable = 0, _ make: () -> T) -> T {
        if writing > 0 { return make() }
        let key: [AnyHashable] = [version, Clock.nowMs() / 86_400_000, extra]
        if let hit = memo[name], hit.key == key, let v = hit.value as? T { return v }
        let v = make()
        memo[name] = (key, v)
        return v
    }

    var allTxns: [TxnEntity] { cached("allTxns") { txns.values.sorted { $0.timestamp != $1.timestamp ? $0.timestamp > $1.timestamp : $0.id > $1.id } } }
    /// Analysis rows. "Not mine" accounts' transactions are marked (left out of every total) and
    /// each row carries its account's display name.
    var views: [TxnView] {
        cached("views") {
            let b = book
            return allTxns.map { $0.toView(book: b) }
        }
    }
    func records(of txnId: Int64) -> [RecordEntity] {
        (recIdsByTxn[txnId] ?? []).compactMap { records[$0] }.sorted { $0.p.timestamp != $1.p.timestamp ? $0.p.timestamp < $1.p.timestamp : $0.id < $1.id }
    }
    var openReviews: [ReviewEntity] { reviews.values.filter { !$0.resolved }.sorted { $0.id > $1.id } }
    var openUnparsed: [UnparsedEntity] { unparsed.values.filter { !$0.dismissed }.sorted { $0.timestamp > $1.timestamp } }
    var allCardEvents: [CardEvent] { cardEvents.values.sorted { $0.timestamp != $1.timestamp ? $0.timestamp < $1.timestamp : $0.id < $1.id } }
    var countsBySource: [Source: Int] { records.values.reduce(into: [:]) { $0[$1.p.source, default: 0] += 1 } }

    // MARK: ingest

    @discardableResult
    func ingest(_ record: ParsedRecord) -> Outcome {
        write {
            let o = ingestLocked(record)
            applyRulesAfterIngest()
            return o
        }
    }

    @discardableResult
    func ingestAll(_ list: [ParsedRecord]) -> [Outcome: Int] {
        write {
            var counts: [Outcome: Int] = [:]
            // Oldest first so live records come before later statement rows of the same day.
            for r in list.enumerated().sorted(by: { $0.element.timestamp != $1.element.timestamp ? $0.element.timestamp < $1.element.timestamp : $0.offset < $1.offset }) {
                counts[ingestLocked(r.element), default: 0] += 1
            }
            applyRulesAfterIngest()
            return counts
        }
    }

    private func hashExists(_ h: String) -> Bool { recHashCount[h] != nil }

    /// A pasted message and the same message captured by the Shortcut have different senders and
    /// timestamps, so the matcher would keep both when there's no reference number. Same for one SMS
    /// handed over by two automations, one with the Sender field and one without.
    private func isSameMessageSeen(_ r: ParsedRecord) -> Bool {
        guard r.source == .SMS else { return false }
        let text = r.raw.collapseSpaces()
        let wild: Set<String> = [SmsParser.PASTE_SENDER, SmsParser.UNKNOWN_SENDER]
        return (smsRecIdsByText[text] ?? []).contains { id in
            guard let e = records[id] else { return false }
            guard e.p.source == .SMS, e.p.sender != r.sender, wild.contains(e.p.sender) || wild.contains(r.sender) else { return false }
            let pasted = e.p.sender == SmsParser.PASTE_SENDER || r.sender == SmsParser.PASTE_SENDER
            let window: Int64 = pasted ? 36 * 3_600_000 : Matcher.NEAR_DUP_WINDOW_MS
            return abs(e.p.timestamp - r.timestamp) <= window && e.p.raw.collapseSpaces() == text
        }
    }

    private func ingestLocked(_ record: ParsedRecord) -> Outcome {
        // Deleted by the user: the same SMS / statement row / email read again stays deleted.
        if deletedHashes[record.rawHash] != nil { return .DUPLICATE }
        if hashExists(record.rawHash) || isSameMessageSeen(record) { return .DUPLICATE }
        // A copy of a deleted payment from another source (statement row, email receipt).
        let pre = DeletedPayments.keyPrefix(amountPaise: record.amountPaise)
        let ghosts = deletedHashes.keys.filter { $0.hasPrefix(pre) }.sorted().enumerated()
            .compactMap { DeletedPayments.decode($0.element, ghostId: -Int64($0.offset + 1)) }
        let evidence = duplicateEvidence
        if DeletedPayments.matches(record, ghosts, zone: zone, learned: evidence.learned) { return .DUPLICATE }
        let window: Int64 = 2 * 86_400_000
        let nr = record.ref.map(Matcher.normRef)
        let near = (txnIdsByAmount[record.amountPaise] ?? []).compactMap { txns[$0] }.filter { abs($0.timestamp - record.timestamp) <= window }
        let byRefIds = nr.map { ref in Set((txnIdsByRecRef[ref] ?? [:]).keys) } ?? []
        var ids = Set(near.map(\.id)); ids.formUnion(byRefIds)
        let cands = ids.sorted().compactMap(candidate)
        switch Matcher.decide(record, cands, zone: zone, book: book, evidence: evidence) {
        case .duplicate: return .DUPLICATE
        case .new: _ = newTxn(record); return .ADDED
        case .merge(let txnId, _):
            if let c = cands.first(where: { $0.txnId == txnId }) {
                let why = Matcher.mergeReason(record, c, book: book, evidence: evidence)
                putReason(MergeReason(recordHash: record.rawHash, withHash: why.with?.rawHash, code: why.code, createdAt: Clock.nowMs()))
            }
            putRec(.from(id: max(maxRecId, recFloor) + 1, txnId: txnId, record))
            refresh(txnId)
            return .MERGED
        case .link(let otherId, let type):
            let id = newTxn(record)
            guard let other = txns[otherId], let mine = txns[id] else { return .ADDED }
            switch type {
            case .TRANSFER:
                link(mine.id, other.id)
            case .OFFSET:
                var (credit, debit) = mine.direction == .CREDIT ? (mine, other) : (other, mine)
                credit.offsetOfId = debit.id
                // A reversal SMS rarely names the shop; show the original payment's merchant.
                credit.counterparty = credit.counterparty ?? debit.counterparty
                if !credit.categoryLocked { credit.category = .REFUND }
                putTxn(credit); _ = debit
            }
            return .LINKED
        case .ask(let otherId, let score, let asTransfer):
            let id = newTxn(record)
            putRev(ReviewEntity(id: max(maxRevId, revFloor) + 1, txnId: id, otherTxnId: otherId, asTransfer: asTransfer, score: score))
            return .ASKED
        }
    }

    private func candidate(_ id: Int64) -> Matcher.Candidate? {
        guard let t = txns[id] else { return nil }
        return Matcher.Candidate(txnId: t.id, amountPaise: t.amountPaise, direction: t.direction, kind: t.kind,
                                 timestamp: t.timestamp, records: records(of: t.id).map { $0.p },
                                 linked: t.transferPeerId != nil || t.categoryLocked || t.offsetOfId != nil)
    }

    private func newTxn(_ r: ParsedRecord) -> Int64 {
        let id = max(maxTxnId, txnFloor) + 1
        var t = TxnEntity(id: id, amountPaise: r.amountPaise, direction: r.direction, kind: r.kind, channel: r.channel,
                          timestamp: r.timestamp, counterparty: r.counterparty, category: .OTHER,
                          accountLast4: r.accountLast4, ref: r.ref.map(Matcher.normRef), timeKnown: r.timeKnown)
        t.category = AccountRules.category(t, records: [r], peer: nil, book: book, overrides: overrides)
        putTxn(t)
        putRec(.from(id: max(maxRecId, recFloor) + 1, txnId: id, r))
        return id
    }

    /// Recompute a transaction's best fields from all its records.
    private func refresh(_ txnId: Int64) {
        guard var t = txns[txnId] else { return }
        let recs = records(of: txnId).map(\.p)
        if recs.isEmpty { deleteTxn(txnId); return }
        let live = recs.filter(\.timeKnown)
        let name = recs.compactMap { r in r.counterparty.map { ($0, nameRank(r.source, $0)) } }
            .enumerated().max { a, b in a.element.1 != b.element.1 ? a.element.1 < b.element.1 : a.offset > b.offset }?.element.0
        let kind = recs.map(\.kind).first { $0 != .PAYMENT } ?? .PAYMENT
        t.timestamp = (live.min { $0.timestamp < $1.timestamp } ?? recs[0]).timestamp
        t.timeKnown = !live.isEmpty
        t.counterparty = name
        t.kind = kind
        t.channel = recs.map(\.channel).first { $0 != .OTHER } ?? .OTHER
        t.accountLast4 = recs.compactMap(\.accountLast4).first
        t.ref = recs.compactMap(\.ref).first
        if !t.categoryLocked { t.category = autoCategory(t, recs) }
        putTxn(t)
    }

    // MARK: account rules (docs/specs/my-accounts.md §5)

    private var bookCache: AccountBook?
    /// A new account, card or type guess appeared: the next ingest re-evaluates everything, not
    /// only the touched transactions (a card learned after its payments, a first SMS from an account).
    private var rulesStale = false

    private func applyRulesAfterIngest() {
        _ = applyRulesLocked(scope: rulesStale ? nil : Array(dirtyTxn))
        rulesStale = false
    }

    /// The user's accounts and self IDs as the rules see them. Rebuilt only when accounts, self IDs,
    /// card events or the set of seen accounts change, so ingest never rescans the history.
    var book: AccountBook {
        if let b = bookCache { return b }
        var cards: [String: String] = [:]
        for e in cardEvents.values.sorted(by: { $0.timestamp < $1.timestamp }) where e.issuer != CardAlerts.UNKNOWN_ISSUER || cards[e.cardLast4] == nil {
            cards[e.cardLast4] = e.issuer
        }
        let b = AccountBook(stats: accountStats, cards: cards, rows: Array(accountRows.values), selfIds: Array(selfIds.values))
        bookCache = b
        return b
    }

    /// The category the rules give an unlocked transaction.
    private func autoCategory(_ t: TxnEntity, _ recs: [ParsedRecord]? = nil) -> Category {
        AccountRules.category(t, records: recs ?? records(of: t.id).map(\.p), peer: t.transferPeerId.flatMap { txns[$0] },
                              book: book, overrides: overrides)
    }

    /// Links two transactions as the two sides of one transfer and categorises both.
    private func link(_ a: Int64, _ b: Int64) {
        guard a != b, var x = txns[a], var y = txns[b] else { return }
        x.transferPeerId = y.id; y.transferPeerId = x.id
        putTxn(x); putTxn(y)
        for id in [a, b] { if var t = txns[id], !t.categoryLocked { t.category = autoCategory(t); putTxn(t) } }
    }

    /// Links own-account transfers and re-derives categories for `scope` (nil = everything) and
    /// whatever they pair with. Never touches locked categories, notes, exclusions or deletions.
    /// Returns the ids whose stored transaction changed.
    @discardableResult
    private func applyRulesLocked(scope: [Int64]?) -> Set<Int64> {
        let b = book
        var ids = scope ?? Array(txns.keys)
        if ids.isEmpty { return [] }
        let before = Dictionary(uniqueKeysWithValues: ids.compactMap { id in txns[id].map { (id, $0) } })
        // Links and questions the records no longer support go first, so a freed side can pair again.
        let dropped = dropThirdPartyTransfers(scope: ids, book: b)
        ids += dropped.subtracting(ids)
        var changed = dropped
        if !b.accounts.isEmpty {
            var sideCache: [Int64: AccountRules.Side] = [:]
            func side(_ id: Int64) -> AccountRules.Side? {
                if let s = sideCache[id] { return s }
                guard let t = txns[id] else { return nil }
                let s = AccountRules.Side(t, records: records(of: id).map(\.p))
                sideCache[id] = s
                return s
            }
            // The user answered "No, keep both" (or merged) for these: never link them.
            let blocked = Set(reviews.values.filter(\.resolved).map { AccountRules.PairKey($0.txnId, $0.otherTxnId) })
            let pairs = AccountRules.pairs(scope: ids, sides: side, neighbours: { id in Array(self.txns[id].flatMap { self.txnIdsByAmount[$0.amountPaise] } ?? []) },
                                           blocked: blocked, book: b, zone: zone)
            for (d, c) in pairs {
                link(d, c)
                changed.insert(d); changed.insert(c)
                // A suggestion for this pair is moot. Deleted, not resolved: resolved means you answered.
                for rv in reviews.values where !rv.resolved && AccountRules.PairKey(rv.txnId, rv.otherTxnId) == AccountRules.PairKey(d, c) {
                    removeRev(rv.id)
                }
            }
        }
        var all = Set(ids)
        for id in ids { if let p = txns[id]?.transferPeerId { all.insert(p) } }
        all.formUnion(changed)
        for id in all.sorted() {
            guard var t = txns[id], !t.categoryLocked else { continue }
            let c = autoCategory(t)
            if c != t.category { t.category = c; putTxn(t); changed.insert(id) }
        }
        return Set(changed.filter { before[$0] != txns[$0] || before[$0] == nil })
    }

    /// Removes automatic transfer links, and open "transfer between your accounts?" questions, that
    /// third-party evidence rules out (spec my-accounts §5a). Links you confirmed or that share a
    /// reference stay. Returns the transactions unlinked.
    private func dropThirdPartyTransfers(scope: [Int64], book b: AccountBook) -> Set<Int64> {
        func allowed(_ x: TxnEntity, _ y: TxnEntity) -> Bool {
            let (d, c) = x.direction == .DEBIT ? (x, y) : (y, x)
            return AccountRules.allowsTransfer(debit: .init(d, records: records(of: d.id).map(\.p)),
                                               credit: .init(c, records: records(of: c.id).map(\.p)), book: b)
        }
        func refs(_ id: Int64) -> Set<String> { Set(records(of: id).compactMap { Matcher.usableRef($0.p) }) }
        var confirmed: Set<AccountRules.PairKey>?
        var out = Set<Int64>()
        for id in scope {
            guard var t = txns[id], let p = t.transferPeerId, var peer = txns[p], t.direction != peer.direction else { continue }
            if allowed(t, peer) || !refs(id).isDisjoint(with: refs(p)) { continue }
            if confirmed == nil { confirmed = Set(reviews.values.filter { $0.resolved && $0.asTransfer }.map { .init($0.txnId, $0.otherTxnId) }) }
            if confirmed!.contains(.init(id, p)) { continue }
            t.transferPeerId = nil; peer.transferPeerId = nil
            putTxn(t); putTxn(peer)
            out.formUnion([id, p])
        }
        let inScope = Set(scope)
        for rv in reviews.values where !rv.resolved && rv.asTransfer && (inScope.contains(rv.txnId) || inScope.contains(rv.otherTxnId)) {
            if let x = txns[rv.txnId], let y = txns[rv.otherTxnId], x.direction != y.direction, !allowed(x, y) { removeRev(rv.id) }
        }
        return out
    }

    /// Re-evaluates every transaction (accounts or self IDs changed). Returns how many changed.
    @discardableResult
    func recomputeAccountRules() -> Int { write { applyRulesLocked(scope: nil).count } }

    /// How many transactions an account change touched: stored changes plus "not mine" flips.
    private func notMineFlips(_ old: AccountBook, _ new: AccountBook) -> Set<Int64> {
        Set(txns.values.filter { old.isNotMine($0.accountLast4) != new.isNotMine($0.accountLast4) }.map(\.id))
    }

    /// Saves an edited or added account and applies the rules to existing data in one write.
    /// Returns the number of transactions whose counting changed. Nickname / bank edits change none.
    @discardableResult
    func saveAccount(_ row: AccountRow) -> Int {
        var r = row
        r.nickname = r.nickname.flatMap { $0.trimmed.isEmpty ? nil : String($0.trimmed.prefix(AccountRow.NICKNAME_MAX)) }
        if r.linkedTo == r.key { r.linkedTo = nil }
        return write {
            let old = book
            accountRows[r.key] = r; dirtyAccount.insert(r.key); bookCache = nil
            let new = book
            if Self.sameRules(old, new) { return 0 }
            return applyRulesLocked(scope: nil).union(notMineFlips(old, new)).count
        }
    }

    /// Puts an account back as it was (Undo), or forgets the user's edits (`row` nil).
    @discardableResult
    func setAccountRow(_ key: String, _ row: AccountRow?) -> Int {
        write {
            let old = book
            accountRows[key] = row; dirtyAccount.insert(key); bookCache = nil
            let new = book
            if Self.sameRules(old, new) { return 0 }
            return applyRulesLocked(scope: nil).union(notMineFlips(old, new)).count
        }
    }

    /// Only manual accounts without transactions can be deleted.
    func canDeleteAccount(_ key: String) -> Bool {
        guard let r = accountRows[key], r.manual else { return false }
        return !txns.values.contains { book.account($0.accountLast4)?.key == key } && accountStats[r.last4] == nil
    }

    @discardableResult
    func deleteAccount(_ key: String) -> Bool {
        guard canDeleteAccount(key) else { return false }
        setAccountRow(key, nil)
        return true
    }

    /// Adds / removes one of the user's names or UPI IDs and re-categorises unlocked transactions.
    @discardableResult
    func addSelfId(_ id: SelfId) -> Int {
        write {
            selfIds[id.value] = id; dirtySelfId.insert(id.value); bookCache = nil
            return applyRulesLocked(scope: nil).count
        }
    }

    @discardableResult
    func removeSelfId(_ value: String) -> Int {
        write {
            selfIds[value] = nil; dirtySelfId.insert(value); bookCache = nil
            return applyRulesLocked(scope: nil).count
        }
    }

    /// Whether two books count money the same way (names aside).
    private static func sameRules(_ a: AccountBook, _ b: AccountBook) -> Bool {
        func strip(_ x: AccountBook) -> [String: [String?]] {
            x.accounts.mapValues { [$0.type.rawValue, $0.mine ? "1" : "0", $0.linkedTo, $0.typeSetByUser ? "u" : "g"] }
        }
        return strip(a) == strip(b) && a.selfIds.map(\.value) == b.selfIds.map(\.value)
    }

    /// True when the hash belongs to a stored or deleted record.
    func knowsHash(_ h: String) -> Bool { recHashCount[h] != nil || deletedHashes[h] != nil }

    private func nameRank(_ source: Source, _ name: String) -> Int {
        let base: Int
        switch source { case .NOTIFICATION: base = 40; case .ORDER: base = 35; case .SMS: base = 30; case .STATEMENT: base = 20; case .MANUAL: base = 50 }
        return base - (name.contains("@") ? 15 : 0) - (name.contains(where: \.isNumber) ? 5 : 0)
    }

    // MARK: user actions

    func setCategory(_ txnId: Int64, _ category: Category, applyToMerchant: Bool) {
        write {
            guard var t = txns[txnId] else { return }
            t.category = category; t.categoryLocked = true
            putTxn(t)
            if applyToMerchant, let name = t.counterparty, !name.trimmed.isEmpty {
                let key = Similarity.key(name)
                overrides[key] = category; dirtyKV = true
                for other in txns.values where other.id != txnId && !other.categoryLocked && other.transferPeerId == nil && other.kind == .PAYMENT {
                    // The rules apply the new override, unless an account rule decides (card bill, transfer, …).
                    if let cp = other.counterparty, Similarity.key(cp) == key {
                        var o = other; o.category = autoCategory(o); if o != other { putTxn(o) }
                    }
                }
            }
        }
    }

    func setExcluded(_ txnId: Int64, _ excluded: Bool) { write { if var t = txns[txnId] { t.excluded = excluded; putTxn(t) } } }
    func setNote(_ txnId: Int64, _ note: String) { write { if var t = txns[txnId] { t.note = note.trimmed.isEmpty ? nil : note; putTxn(t) } } }

    /// Take one record out of a merged transaction and make it its own transaction.
    func unmerge(_ recordId: Int64) {
        write {
            guard let r = records[recordId] else { return }
            let old = r.txnId
            if records(of: old).count < 2 { return }
            let p = r.p
            // The moved record's reason goes. If it had none, it was the one the others joined:
            // one of them takes that place.
            if mergeReasons[p.rawHash] != nil { removeReason(p.rawHash) }
            else {
                let rest = records(of: old).filter { $0.id != recordId }
                let next = rest.first { mergeReasons[$0.p.rawHash]?.withHash == p.rawHash }
                    ?? (rest.allSatisfy { mergeReasons[$0.p.rawHash] != nil } ? rest.first : nil)
                if let next { removeReason(next.p.rawHash) }
            }
            let id = max(maxTxnId, txnFloor) + 1
            var nt = TxnEntity(id: id, amountPaise: p.amountPaise, direction: p.direction, kind: p.kind, channel: p.channel,
                               timestamp: p.timestamp, counterparty: p.counterparty, category: .OTHER,
                               accountLast4: p.accountLast4, ref: p.ref, timeKnown: p.timeKnown)
            nt.category = AccountRules.category(nt, records: [p], peer: nil, book: book, overrides: overrides)
            putTxn(nt)
            var moved = r; moved.txnId = id; putRec(moved)
            refresh(old)
            // The user split these: never ask (or merge) them again.
            putResolvedReview(old, id)
        }
    }

    func resolveReview(_ reviewId: Int64, accept: Bool) {
        write {
            guard var review = reviews[reviewId] else { return }
            if accept, var a = txns[review.otherTxnId], var b = txns[review.txnId] {
                if review.asTransfer {
                    a.transferPeerId = b.id; b.transferPeerId = a.id
                    putTxn(a); putTxn(b)
                    // The user confirmed a transfer; the account types say which kind (card bill, EMI, …).
                    for id in [a.id, b.id] { if var t = txns[id] { t.category = autoCategory(t); putTxn(t) } }
                } else {
                    learn(a, b, same: true)
                    mergeLocked(keep: a.id, gone: b.id, why: .confirmed)
                }
            } else if !accept && !review.asTransfer, let a = txns[review.otherTxnId], let b = txns[review.txnId] {
                learn(a, b, same: false)
            }
            review.resolved = true
            putRev(review)
            // Combining may bring a payee's name to one side of a transfer link.
            if accept && !review.asTransfer { _ = applyRulesLocked(scope: [review.otherTxnId]) }
        }
    }

    // MARK: duplicates (docs/specs/smarter-duplicates.md)

    /// What the matcher may consult: learned merchant pairs and the accounts' balance chains.
    var duplicateEvidence: DuplicateEvidence {
        var e = DuplicateEvidence()
        for p in merchantPairs.values { if p.same { e.learned.insert(p.key) } else { e.different[p.key] = p } }
        e.chain = { [unowned self] r, c in MainActor.assumeIsolated { balanceChain(r, c) } }
        e.reversedBetween = { [unowned self] r, c in MainActor.assumeIsolated { reversedBetween(r, c) } }
        return e
    }

    /// The balances either side of a record and a candidate on one account: did it move once or twice?
    private func balanceChain(_ r: ParsedRecord, _ c: Matcher.Candidate) -> BalanceVerdict {
        guard let l4 = r.accountLast4, !balanceRecIds.isEmpty, !c.accounts.isEmpty else { return .unknown }
        let b = book
        let keys = balanceRecIds.keys.filter { b.same($0, l4) }
        if keys.isEmpty || !c.accounts.allSatisfy({ b.same($0, l4) }) { return .unknown }
        let pair = c.records + [r]
        // Balances printed by the copies themselves are compared directly, not here.
        var start = pair.map(\.timestamp).min()!, end = pair.map(\.timestamp).max()!
        if pair.contains(where: { !$0.timeKnown || $0.source == .STATEMENT }) {
            start = EpochDay.ms(EpochDay.from(ms: start, zone: zone), hour: 0, zone: zone)
            end = EpochDay.ms(EpochDay.from(ms: end, zone: zone) + 1, hour: 0, zone: zone) - 1
        }
        var before: RecordEntity? = nil, after: RecordEntity? = nil
        for k in keys {
            for id in balanceRecIds[k] ?? [] {
                guard let o = records[id], o.txnId != c.txnId else { continue }
                if o.p.timestamp < start && (before.map { (o.p.timestamp, o.id) > ($0.p.timestamp, $0.id) } ?? true) { before = o }
                if o.p.timestamp > end && (after.map { (o.p.timestamp, o.id) < ($0.p.timestamp, $0.id) } ?? true) { after = o }
            }
        }
        guard let x = before, let y = after, x.txnId != y.txnId else { return .unknown }
        var otherNet: Int64 = 0
        let endDays = [EpochDay.from(ms: x.p.timestamp, zone: zone), EpochDay.from(ms: y.p.timestamp, zone: zone)]
        let unsure = Set(reviews.values.filter { !$0.resolved && !$0.asTransfer }.flatMap { [$0.txnId, $0.otherTxnId] })
        // One slice either side covers the whole of both end days.
        for slice in (Self.slice(x.p.timestamp) - 1)...(Self.slice(y.p.timestamp) + 1) {
            for id in txnIdsBySlice[slice] ?? [] {
                guard let t = txns[id], t.id != c.txnId && t.id != x.txnId && t.kind != .FAILED else { continue }
                let between = t.timestamp > x.p.timestamp && t.timestamp <= y.p.timestamp
                // A day-only movement on an end day could be on either side of that balance.
                let unplaced = !t.timeKnown && endDays.contains(EpochDay.from(ms: t.timestamp, zone: zone))
                if !between && !unplaced { continue }
                // The record's own transaction (the scan compares stored ones) is not "another" movement.
                if t.amountPaise == r.amountPaise && t.direction == r.direction && records(of: t.id).contains(where: { $0.p.rawHash == r.rawHash }) { continue }
                if t.accountLast4.map({ !b.same($0, l4) }) ?? false { continue }
                // Unplaced, or possibly counted twice: no conclusion.
                if unplaced || unsure.contains(t.id) { return .unknown }
                // A movement with no account could be on this one: no conclusion.
                if t.accountLast4 == nil { return .unknown }
                otherNet += t.direction == .CREDIT ? t.amountPaise : -t.amountPaise
            }
        }
        return BalanceEvidence.chain(before: x.p.balancePaise!, after: y.p.balancePaise!, otherNet: otherNet,
                                     amountPaise: r.amountPaise, direction: r.direction)
    }

    /// The same amount went back the other way between the two copies (debit, reversal, debit again).
    private func reversedBetween(_ r: ParsedRecord, _ c: Matcher.Candidate) -> Bool {
        let lo = min(r.timestamp, c.timestamp), hi = max(r.timestamp, c.timestamp)
        let dayLo = EpochDay.from(ms: lo, zone: zone), dayHi = EpochDay.from(ms: hi, zone: zone)
        let exact = r.timeKnown && c.records.contains(where: \.timeKnown)
        return (txnIdsByAmount[r.amountPaise] ?? []).contains { id in
            guard let t = txns[id], t.direction != r.direction, t.kind != .FAILED else { return false }
            if let a = r.accountLast4, let ta = t.accountLast4, !book.same(a, ta) { return false }
            if exact && t.timeKnown { return t.timestamp >= lo && t.timestamp <= hi }
            let d = EpochDay.from(ms: t.timestamp, zone: zone)
            return d >= dayLo && d <= dayHi
        }
    }

    /// Remembers the merchants of two transactions the user called the same payment, or not.
    private func learn(_ a: TxnEntity, _ b: TxnEntity, same: Bool) {
        let aliases = MerchantAliases.shared
        let names = { (id: Int64) in Set(self.records(of: id).compactMap(\.p.counterparty)) }
        let day = EpochDay.from(ms: b.timestamp, zone: zone)
        for x in names(a.id).sorted() {
            for y in names(b.id).sorted() {
                // A numbered name (a QR code, a terminal) loses its digits in the key and would stand for
                // every such shop: never learned as "the same".
                if same && (MerchantAliases.hasNumber(x) || MerchantAliases.hasNumber(y)) { continue }
                guard let k = aliases.pairKey(x, y) else { continue }
                merchantPairs[k] = MerchantPair(a: k.a, b: k.b, createdAt: Clock.nowMs(), same: same,
                                                amountPaise: same ? 0 : b.amountPaise, day: same ? 0 : day)
                dirtyPairs.insert(k)
            }
        }
    }

    private func putResolvedReview(_ a: Int64, _ b: Int64) {
        putRev(ReviewEntity(id: max(maxRevId, revFloor) + 1, txnId: b, otherTxnId: a, asTransfer: false, score: 0, resolved: true))
    }

    /// One payment: `gone`'s records move to `keep`, with the user's note, category, exclusion and
    /// links that only `gone` had.
    private func mergeLocked(keep: Int64, gone: Int64, why: Matcher.MergeCode? = nil) {
        guard keep != gone, var k = txns[keep], let g = txns[gone] else { return }
        recordMerge(keep: keep, gone: gone, why: why)
        for var r in records(of: gone) { r.txnId = keep; putRec(r) }
        k.note = k.note ?? g.note
        if g.categoryLocked && !k.categoryLocked { k.category = g.category; k.categoryLocked = true }
        k.excluded = k.excluded || g.excluded
        if k.transferPeerId == nil, let p = g.transferPeerId, p != keep, var peer = txns[p] {
            // A transfer you confirmed stays confirmed under the id that survives.
            for var rv in reviews.values where rv.resolved && rv.asTransfer && AccountRules.PairKey(rv.txnId, rv.otherTxnId) == AccountRules.PairKey(gone, p) {
                rv.txnId = keep; rv.otherTxnId = p; putRev(rv)
            }
            k.transferPeerId = p; peer.transferPeerId = keep; putTxn(peer)
        } else if let p = g.transferPeerId, var peer = txns[p], peer.transferPeerId == gone {
            peer.transferPeerId = nil
            if !peer.categoryLocked { peer.category = autoCategory(peer) }
            putTxn(peer)
        }
        k.offsetOfId = k.offsetOfId ?? (g.offsetOfId == keep ? nil : g.offsetOfId)
        for var t in txns.values where t.offsetOfId == gone && t.id != keep { t.offsetOfId = keep; putTxn(t) }
        putTxn(k)
        deleteTxn(gone)
        txnFloor = max(txnFloor, gone)
        for var rv in reviews.values where !rv.resolved && (rv.txnId == gone || rv.otherTxnId == gone) { rv.resolved = true; putRev(rv) }
        refresh(keep)
        // Questions that can no longer be true (keep now has that feed already) are closed.
        for var rv in reviews.values where !rv.resolved && !rv.asTransfer && (rv.txnId == keep || rv.otherTxnId == keep) {
            let other = rv.txnId == keep ? rv.otherTxnId : rv.txnId
            guard let o = candidate(other), let me = candidate(keep) else { continue }
            if o.records.contains(where: { r in !Matcher.mayBeSame(r, me, normRef: r.ref.map(Matcher.normRef), zone: zone, book: book) }) {
                rv.resolved = true; putRev(rv)
            }
        }
    }

    private func putReason(_ r: MergeReason) { mergeReasons[r.recordHash] = r; dirtyReasons.insert(r.recordHash) }
    private func removeReason(_ hash: String) { if mergeReasons[hash] != nil { mergeReasons[hash] = nil; dirtyReasons.insert(hash) } }

    /// The reason for two transactions becoming one, on the record of `gone` that has none yet (the
    /// others there already say why they joined). `why` nil: from the matcher's rules.
    private func recordMerge(keep: Int64, gone: Int64, why: Matcher.MergeCode?) {
        let moved = records(of: gone)
        guard let r = (moved.first { mergeReasons[$0.p.rawHash] == nil } ?? moved.first)?.p, let c = candidate(keep), !c.records.isEmpty else { return }
        let evidence = duplicateEvidence
        var found = Matcher.mergeReason(r, c, book: book, evidence: evidence)
        // A reference or balance may sit on any of the moved records.
        let strength = Matcher.MergeCode.allCases
        for m in moved where m.p.rawHash != r.rawHash {
            let other = Matcher.mergeReason(m.p, c, book: book, evidence: evidence)
            if [.ref, .balance, .balanceChain].contains(other.code), strength.firstIndex(of: other.code)! < strength.firstIndex(of: found.code)! {
                found = other
            }
        }
        putReason(MergeReason(recordHash: r.rawHash, withHash: found.with?.rawHash, code: why ?? found.code, createdAt: Clock.nowMs()))
    }

    struct ScanResult {
        /// New questions.
        let found: Int
        /// Merged because the balances prove it.
        let merged: Int
        let undo: MergeUndo?
    }

    /// What the scan's merges replaced, for Undo.
    struct MergeUndo {
        fileprivate let generation: Int
        fileprivate let txns: [TxnEntity]
        fileprivate let records: [RecordEntity]
        fileprivate let reviews: [ReviewEntity]
        fileprivate let pairs: [(keep: Int64, gone: Int64)]
        /// Merge reasons and learned merchant pairs as they were (nil: there was none).
        fileprivate var reasons: [String: MergeReason?] = [:]
        fileprivate var learned: [MerchantPair.Key: MerchantPair?] = [:]
        /// The scan's pairs are not asked about again after Undo; the user's own "combine" leaves
        /// everything exactly as it was.
        fileprivate var keepSeparate = true
    }

    /// "Check for duplicates": the rules run again across stored transactions (same account, ±1 day,
    /// same amount). Only balance-proven pairs are merged; the rest become questions. A pair that
    /// was ever asked about, or split by the user, is left alone.
    @discardableResult
    func findDuplicates() -> ScanResult {
        write {
            let asked = Set(reviews.values.map { AccountRules.PairKey($0.txnId, $0.otherTxnId) })
            // One question per transaction at a time.
            var used = Set(reviews.values.filter { !$0.resolved }.flatMap { [$0.txnId, $0.otherTxnId] })
            let evidence = duplicateEvidence
            let b = book
            var found: [(a: Int64, b: Int64, proven: Bool, score: Int, gap: Int64)] = []
            var cache: [Int64: Matcher.Candidate] = [:]
            @MainActor func cand(_ id: Int64) -> Matcher.Candidate? {
                if let c = cache[id] { return c }
                cache[id] = candidate(id)
                return cache[id]
            }
            for ids in txnIdsByAmount.values where ids.count > 1 {
                let list = ids.compactMap { txns[$0] }.sorted { ($0.timestamp, $0.id) < ($1.timestamp, $1.id) }
                for (i, x) in list.enumerated() {
                    for y in list.dropFirst(i + 1) {
                        if y.timestamp - x.timestamp > 3 * 86_400_000 { break }
                        let (old, new) = x.id < y.id ? (x, y) : (y, x)
                        if asked.contains(AccountRules.PairKey(old.id, new.id)) { continue }
                        guard let c = cand(old.id), let d = cand(new.id), neverPaired(old, new, c, d) == nil else { continue }
                        switch Matcher.compare(c, d, zone: zone, book: b, evidence: evidence) {
                        case .distinct: continue
                        case .proven: found.append((old.id, new.id, true, Matcher.PROVEN, y.timestamp - x.timestamp))
                        case .suspect(let s): found.append((old.id, new.id, false, s, y.timestamp - x.timestamp))
                        }
                    }
                }
            }
            // A transaction with two proven partners is not proven at all.
            var partners: [Int64: Int] = [:]
            for f in found where f.proven { partners[f.a, default: 0] += 1; partners[f.b, default: 0] += 1 }
            func edited(_ t: TxnEntity) -> Bool { t.categoryLocked || t.note != nil || t.excluded || t.transferPeerId != nil || t.offsetOfId != nil }
            var asks = 0
            var merges: [(keep: Int64, gone: Int64)] = []
            var beforeRecs: [RecordEntity] = []
            let originalTxns = txns, originalReviews = reviews
            var beforeReasons: [String: MergeReason?] = [:]
            // Best first, closest in time first: one-to-one.
            for f in found.sorted(by: { ($0.proven ? 0 : 1, -$0.score, $0.gap, $0.a, $0.b) < ($1.proven ? 0 : 1, -$1.score, $1.gap, $1.a, $1.b) }) {
                guard !used.contains(f.a), !used.contains(f.b), let x = txns[f.a], let y = txns[f.b] else { continue }
                used.insert(f.a); used.insert(f.b)
                if f.proven && partners[f.a] == 1 && partners[f.b] == 1 && !(edited(x) && edited(y)) {
                    let (keep, gone) = edited(y) ? (y, x) : (x, y)
                    let was = beforeMerge(keep: keep.id, gone: gone.id)
                    beforeRecs += was.records
                    beforeReasons.merge(was.reasons) { a, _ in a }
                    merges.append((keep.id, gone.id))
                    mergeLocked(keep: keep.id, gone: gone.id)
                } else {
                    putRev(ReviewEntity(id: max(maxRevId, revFloor) + 1, txnId: f.b, otherTxnId: f.a, asTransfer: false, score: f.score))
                    asks += 1
                }
            }
            if !merges.isEmpty { _ = applyRulesLocked(scope: merges.map(\.keep)) }
            let was = changedSince(originalTxns, originalReviews)
            let undo = merges.isEmpty ? nil : MergeUndo(generation: generation, txns: was.txns, records: beforeRecs, reviews: was.reviews, pairs: merges,
                                                        reasons: beforeReasons)
            return ScanResult(found: asks, merged: merges.count, undo: undo)
        }
    }

    /// Puts the scan's merged transactions back. They are not merged or asked about again.
    @discardableResult
    func undoMerges(_ u: MergeUndo) -> Bool {
        guard u.generation == generation, u.pairs.allSatisfy({ txns[$0.keep] != nil && txns[$0.gone] == nil }) else { return false }
        write {
            for t in u.txns { putTxn(t) }
            for r in u.records { putRec(r) }
            for rv in u.reviews { putRev(rv) }
            for (h, x) in u.reasons { mergeReasons[h] = x; dirtyReasons.insert(h) }
            for (k, x) in u.learned { merchantPairs[k] = x; dirtyPairs.insert(k) }
            if u.keepSeparate { for p in u.pairs { putResolvedReview(p.keep, p.gone) } }
        }
        return true
    }

    /// Pairs the duplicate logic leaves alone whatever the records say.
    private func neverPaired(_ old: TxnEntity, _ new: TxnEntity, _ c: Matcher.Candidate, _ d: Matcher.Candidate) -> Matcher.RuledOut? {
        if old.direction != new.direction { return .direction }
        // Two sides of a transfer or a refund pair are already explained.
        if old.transferPeerId == new.id || old.offsetOfId == new.id || new.offsetOfId == old.id { return .linked }
        // Reconciliation adjustments are never matched.
        if (c.records + d.records).contains(where: { $0.source == .MANUAL && $0.raw == Reconcile.ADJUSTMENT_NOTE }) { return .adjustment }
        return nil
    }

    /// The records a merge moves, and their reasons, as they are.
    private func beforeMerge(keep: Int64, gone: Int64) -> (records: [RecordEntity], reasons: [String: MergeReason?]) {
        let recs = records(of: keep) + records(of: gone)
        return (recs, Dictionary(recs.map { ($0.p.rawHash, mergeReasons[$0.p.rawHash]) }, uniquingKeysWith: { a, _ in a }))
    }

    /// The old values of everything changed or removed since the copies were taken, including what
    /// the account rules did after a merge (a transfer that became unambiguous gets linked).
    private func changedSince(_ oldTxns: [Int64: TxnEntity], _ oldReviews: [Int64: ReviewEntity]) -> (txns: [TxnEntity], reviews: [ReviewEntity]) {
        (oldTxns.values.filter { txns[$0.id] != $0 }.sorted { $0.id < $1.id },
         oldReviews.values.filter { reviews[$0.id] != $0 }.sorted { $0.id < $1.id })
    }

    // MARK: check one transaction (docs/specs/explain-transaction.md §2)

    /// The "Check for duplicates" logic for one transaction. Changes nothing: proven pairs are
    /// only labelled, the user decides.
    func checkDuplicates(_ txnId: Int64, now: Int64 = Clock.nowMs()) -> DuplicateCheck {
        var out = DuplicateCheck()
        guard let t = txns[txnId], let mine = candidate(txnId) else { return out }
        let words = ExplainWords(zone: zone, now: now)
        let evidence = duplicateEvidence
        let b = book
        let day = Matcher.dayOf(t.timestamp, zone)
        // ±3 days is the pool to explain; the matcher's own windows still decide.
        let others = (txnIdsByAmount[t.amountPaise] ?? []).compactMap { txns[$0] }
            .filter { $0.id != txnId && $0.direction == t.direction && abs(Matcher.dayOf($0.timestamp, zone) - day) <= 3 }
            .sorted { (abs($0.timestamp - t.timestamp), $0.id) < (abs($1.timestamp - t.timestamp), $1.id) }
        for o in others {
            guard let theirs = candidate(o.id) else { continue }
            // The scan's order: the older transaction first.
            let (old, new, c, d) = t.id < o.id ? (t, o, mine, theirs) : (o, t, theirs, mine)
            func ruledOut(_ why: [Matcher.RuledOut]) {
                out.ruledOut.append(.init(otherId: o.id, text: Explain.ruledOutText(why, t, o, words: words)))
            }
            let pair = AccountRules.PairKey(t.id, o.id)
            let asked = reviews.values.filter { AccountRules.PairKey($0.txnId, $0.otherTxnId) == pair }
            let result = Matcher.compareExplained(c, d, zone: zone, book: b, evidence: evidence)
            let proven = result.verdict == .proven
            func suspect(_ reviewId: Int64?) {
                let e = Explain.evidence(c, d, proven: proven, repo: self)
                out.suspects.append(.init(otherId: o.id, proven: proven, evidenceFor: e.pro, evidenceAgainst: e.con, reviewId: reviewId))
            }
            if let open = asked.first(where: { !$0.resolved && !$0.asTransfer }) { suspect(open.id); continue }
            if let why = neverPaired(old, new, c, d) { ruledOut([why]); continue }
            if !asked.isEmpty {
                // A resolved question doesn't say who resolved it (a merge closes questions too):
                // only a learned "different" is the user's word.
                if d.records.contains(where: { Matcher.knownDifferent($0, c, zone: zone, evidence: evidence) }) { ruledOut([.saidDifferent]) }
                else { ruledOut(result.verdict == .distinct ? result.why : [.answered]) }
                continue
            }
            if result.verdict == .distinct { ruledOut(result.why) } else { suspect(nil) }
        }
        return out
    }

    /// "Same payment — combine": learns the merchants and keeps `keep` (the one on screen).
    func combine(keep: Int64, other: Int64) -> MergeUndo? {
        guard keep != other, let k = txns[keep], let o = txns[other], k.direction == o.direction else { return nil }
        return write {
            let was = beforeMerge(keep: keep, gone: other)
            let originalTxns = txns, originalReviews = reviews
            let pairs = merchantPairs
            learn(k, o, same: true)
            var learned: [MerchantPair.Key: MerchantPair?] = [:]
            for key in Set(pairs.keys).union(merchantPairs.keys) where pairs[key] != merchantPairs[key] { learned[key] = pairs[key] }
            // Answered, for a pair that had been asked.
            for var rv in reviews.values where !rv.resolved && AccountRules.PairKey(rv.txnId, rv.otherTxnId) == AccountRules.PairKey(keep, other) {
                rv.resolved = true; putRev(rv)
            }
            mergeLocked(keep: keep, gone: other, why: .confirmed)
            _ = applyRulesLocked(scope: [keep])
            let changed = changedSince(originalTxns, originalReviews)
            return MergeUndo(generation: generation, txns: changed.txns, records: was.records, reviews: changed.reviews, pairs: [(keep, other)],
                             reasons: was.reasons, learned: learned, keepSeparate: false)
        }
    }

    /// "Different payments": remembered, and the pair isn't asked about again.
    func keepSeparate(_ a: Int64, _ b: Int64) {
        guard a != b, let x = txns[min(a, b)], let y = txns[max(a, b)] else { return }
        write {
            learn(x, y, same: false)
            let pair = AccountRules.PairKey(a, b)
            let asked = reviews.values.filter { AccountRules.PairKey($0.txnId, $0.otherTxnId) == pair }
            if asked.isEmpty { putResolvedReview(x.id, y.id) }
            for var rv in asked where !rv.resolved { rv.resolved = true; putRev(rv) }
        }
    }

    // MARK: card events

    /// Stores a credit-card statement / limit alert. Returns false for a duplicate: the same raw
    /// message, or the same text handed over twice (Shortcut with and without Sender, live and
    /// pasted), which gives a different hash. A statement is the same when card, total and due
    /// date match; a limit snapshot when card, type and amount match within 36 hours.
    @discardableResult
    func addCardEvent(_ e: CardEvent) -> Bool {
        write {
            let added = addCardEventLocked(e)
            if rulesStale { applyRulesAfterIngest() }
            return added
        }
    }

    @discardableResult
    func addCardEvents(_ list: [CardEvent]) -> Int {
        write {
            let n = list.filter { addCardEventLocked($0) }.count
            if rulesStale { applyRulesAfterIngest() }
            return n
        }
    }

    private func addCardEventLocked(_ e: CardEvent) -> Bool {
        let dup = cardEvents.values.contains { o in
            if o.rawHash == e.rawHash { return true }
            guard o.type == e.type, o.cardLast4 == e.cardLast4, o.amountPaise == e.amountPaise else { return false }
            if e.type == .STATEMENT, let due = e.dueDate { return o.dueDate == due && abs(o.timestamp - e.timestamp) <= 45 * 86_400_000 }
            return abs(o.timestamp - e.timestamp) <= 36 * 3_600_000
        }
        if dup { return false }
        var c = e
        c.id = nextId(cardEvents)
        if !cardEvents.values.contains(where: { $0.cardLast4 == c.cardLast4 }) { bookCache = nil; rulesStale = true }
        cardEvents[c.id] = c
        dirtyCard.insert(c.id)
        return true
    }

    func addUnparsed(sender: String, timestamp: Int64, body: String) {
        let h = rawHashOf(.SMS, sender, timestamp, body)
        if unparsed.values.contains(where: { $0.rawHash == h }) { return }
        write {
            let id = nextId(unparsed)
            unparsed[id] = UnparsedEntity(id: id, sender: sender, timestamp: timestamp, body: body, rawHash: h)
            dirtyUnp.insert(id)
        }
    }

    func dismissUnparsed(_ id: Int64) { write { if var u = unparsed[id] { u.dismissed = true; unparsed[id] = u; dirtyUnp.insert(id) } } }

    func setBudget(_ category: Category?, _ paise: Int64?) {
        write {
            let key = category?.rawValue ?? "ALL"
            if let p = paise, p > 0 { budgets[key] = p } else { budgets[key] = nil }
            dirtyKV = true
        }
    }

    /// Cash or anything the bank didn't tell us about.
    @discardableResult
    func addManual(amountPaise: Int64, direction: Direction, who: String, timestamp: Int64, category: Category? = nil, note: String? = nil) -> Outcome {
        let raw = "manual|\(amountPaise)|\(direction.rawValue)|\(who)|\(timestamp)|\(UUID().uuidString)"
        let r = ParsedRecord(source: .MANUAL, sender: "you", timestamp: timestamp, amountPaise: amountPaise, direction: direction,
                             counterparty: who.trimmed.isEmpty ? nil : who.trimmed, rawHash: raw.sha256(), raw: "Added by you: \(who)")
        let outcome = ingest(r)
        // Find the transaction that now holds this record and apply the user's choices.
        if let rec = records.values.first(where: { $0.p.rawHash == r.rawHash }) {
            if let c = category { setCategory(rec.txnId, c, applyToMerchant: false) }
            if let n = note, !n.trimmed.isEmpty { setNote(rec.txnId, n) }
        }
        return outcome
    }

    // MARK: delete

    /// What a delete removed, enough for Undo to put everything back.
    struct DeletedTxns: Identifiable {
        struct LinkPatch { let txnId: Int64; let transferPeerId: Int64?; let offsetOfId: Int64?; let category: Category; let newCategory: Category }
        let id = UUID()
        fileprivate let generation: Int
        let txns: [TxnEntity]
        let records: [RecordEntity]
        let reviews: [ReviewEntity]
        /// Surviving transactions whose transfer / offset link to a deleted one was cleared: old values.
        let links: [LinkPatch]
        /// Tombstones this delete added (not ones that were already there).
        let hashes: [String]
        /// The deleted records' merge reasons.
        let reasons: [MergeReason]
        var count: Int { txns.count }
    }

    /// Hashes that mark a record as deleted: its own rawHash and, for an SMS, the hash the same
    /// text gets when pasted (paste ignores sender and time), so pasting it later doesn't bring it back.
    static func tombstoneHashes(_ p: ParsedRecord) -> [String] {
        var out = [p.rawHash]
        if p.source == .SMS {
            let pasted = rawHashOf(.SMS, SmsParser.PASTE_SENDER, 0, p.raw.collapseSpaces())
            if pasted != p.rawHash { out.append(pasted) }
        }
        return out
    }

    /// Deletes transactions with all their records and the reviews that mention them, clears
    /// transfer / offset links on the other side and tombstones the records' hashes.
    @discardableResult
    func deleteTxns<C: Collection>(_ ids: C, now: Int64 = Clock.nowMs()) -> DeletedTxns? where C.Element == Int64 {
        let idSet = Set(ids).filter { txns[$0] != nil }
        if idSet.isEmpty { return nil }
        return write {
            let gone = idSet.sorted().compactMap { txns[$0] }
            let recs = records.values.filter { idSet.contains($0.txnId) }.sorted { $0.id < $1.id }
            let revs = reviews.values.filter { idSet.contains($0.txnId) || idSet.contains($0.otherTxnId) }.sorted { $0.id < $1.id }
            var links: [DeletedTxns.LinkPatch] = []
            for t in txns.values.sorted(by: { $0.id < $1.id }) where !idSet.contains(t.id) {
                let peerGone = t.transferPeerId.map(idSet.contains) ?? false
                let offsetGone = t.offsetOfId.map(idSet.contains) ?? false
                guard peerGone || offsetGone else { continue }
                var u = t
                if peerGone {
                    u.transferPeerId = nil
                    // No longer a transfer: categorise it as a normal payment again.
                    if !u.categoryLocked {
                        u.category = AccountRules.category(u, records: records(of: u.id).map(\.p), peer: nil, book: book, overrides: overrides)
                    }
                }
                if offsetGone { u.offsetOfId = nil }
                links.append(.init(txnId: t.id, transferPeerId: t.transferPeerId, offsetOfId: t.offsetOfId, category: t.category, newCategory: u.category))
                putTxn(u)
            }
            var added: [String] = []
            for r in recs {
                for h in Self.tombstoneHashes(r.p) where deletedHashes[h] == nil {
                    deletedHashes[h] = now; dirtyDeletedHash.insert(h); added.append(h)
                }
                removeRec(r.id)
            }
            let why = recs.compactMap { mergeReasons[$0.p.rawHash] }
            for x in why { removeReason(x.recordHash) }
            for t in gone {
                let ps = recs.filter { $0.txnId == t.id }.map(\.p)
                if let k = DeletedPayments.encode(amountPaise: t.amountPaise, direction: t.direction, kind: t.kind, timestamp: t.timestamp, records: ps),
                   deletedHashes[k] == nil {
                    deletedHashes[k] = now; dirtyDeletedHash.insert(k); added.append(k)
                }
            }
            for rv in revs { reviews[rv.id] = nil; dirtyRev.insert(rv.id) }
            for t in gone { deleteTxn(t.id) }
            txnFloor = max(txnFloor, gone.map(\.id).max() ?? 0)
            recFloor = max(recFloor, recs.map(\.id).max() ?? 0)
            revFloor = max(revFloor, revs.map(\.id).max() ?? 0)
            return DeletedTxns(generation: generation, txns: gone, records: recs, reviews: revs, links: links, hashes: added, reasons: why)
        }
    }

    /// Undo: the same transactions, records (ids, categories, notes) and reviews come back, links
    /// are restored and the tombstones removed. Void after a restore or wipe.
    @discardableResult
    func undoDelete(_ d: DeletedTxns) -> Bool {
        guard d.generation == generation, d.txns.allSatisfy({ txns[$0.id] == nil }) else { return false }
        write {
            for t in d.txns { putTxn(t) }
            for r in d.records where records[r.id] == nil { putRec(r) }
            for rv in d.reviews where reviews[rv.id] == nil { putRev(rv) }
            for l in d.links {
                guard var t = txns[l.txnId] else { continue }
                if let p = l.transferPeerId, txns[p] != nil { t.transferPeerId = p }
                if let o = l.offsetOfId, txns[o] != nil { t.offsetOfId = o }
                if t.category == l.newCategory { t.category = l.category }
                putTxn(t)
            }
            for h in d.hashes { deletedHashes[h] = nil; dirtyDeletedHash.insert(h) }
            for x in d.reasons { putReason(x) }
        }
        return true
    }

    // MARK: dismissals

    var allDismissals: [Dismissal] { dismissals.values.sorted { $0.createdAt != $1.createdAt ? $0.createdAt > $1.createdAt : $0.key < $1.key } }

    func dismissalSet(now: Int64 = Clock.nowMs()) -> DismissalSet {
        DismissalSet(Array(dismissals.values), today: EpochDay.from(ms: now, zone: zone))
    }

    /// Stores a dismissal (replacing one with the same key). Returns what was there before, for Undo.
    @discardableResult
    func dismiss(_ key: String, kind: DismissalKind, untilEpochDay: Int64? = nil, now: Int64 = Clock.nowMs()) -> Dismissal? {
        write {
            let before = dismissals[key]
            dismissals[key] = Dismissal(key: key, kind: kind, untilEpochDay: untilEpochDay, createdAt: now)
            dirtyDismissal.insert(key)
            return before
        }
    }

    /// Puts back `d` under `key`, or removes the key when nil ("Show again", Undo).
    func setDismissal(_ key: String, _ d: Dismissal?) {
        write { dismissals[key] = d; dirtyDismissal.insert(key) }
    }

    func restoreDismissal(_ key: String) { setDismissal(key, nil) }

    // MARK: on-device AI (docs/specs/on-device-ai.md)

    /// "Add" on an AI reading the user checked: the record goes through the normal ingest (duplicates,
    /// transfers, tombstones), the skipped message leaves the list, and the record is marked as
    /// read by AI when it was actually stored.
    @discardableResult
    func addAIRead(_ r: ParsedRecord, unparsedId: Int64?, markAI: Bool = true, now: Int64 = Clock.nowMs()) -> Outcome {
        write {
            let o = ingestLocked(r)
            applyRulesAfterIngest()
            if markAI && o != .DUPLICATE && recHashCount[r.rawHash] != nil { aiRecords[r.rawHash] = now; dirtyAI.insert(r.rawHash) }
            if let id = unparsedId, var u = unparsed[id] { u.dismissed = true; unparsed[id] = u; dirtyUnp.insert(id) }
            return o
        }
    }

    /// A transaction with a record added from an AI reading.
    func isAIRead(_ txnId: Int64) -> Bool {
        !aiRecords.isEmpty && (recIdsByTxn[txnId] ?? []).contains { records[$0].map { aiRecords[$0.p.rawHash] != nil } ?? false }
    }

    // MARK: reconciliation

    /// The newest "Reconciled ✓" mark of an account.
    func reconciled(_ accountKey: String) -> Reconciliation? {
        reconciliations.values.filter { $0.accountKey == accountKey }.max { $0.throughDay < $1.throughDay }
    }

    func markReconciled(accountKey: String, throughDay: Int64, closingPaise: Int64?, now: Int64 = Clock.nowMs()) {
        write {
            let r = Reconciliation(accountKey: accountKey, throughDay: throughDay, closingPaise: closingPaise, createdAt: now)
            let id = Self.reconId(accountKey, throughDay)
            reconciliations[id] = r; dirtyRecon[id] = r
            if reconCleared[accountKey] != nil { reconCleared[accountKey] = nil; dirtyReconKV = true }
        }
    }

    func unmarkReconciled(_ r: Reconciliation) {
        write { let id = Self.reconId(r.accountKey, r.throughDay); reconciliations[id] = nil; dirtyRecon[id] = r }
    }

    /// Hides the "mark cleared" note.
    func dismissReconNote(_ accountKey: String) { write { reconCleared[accountKey] = nil; dirtyReconKV = true } }

    /// Saves what a statement said. The same file, account and period imported again replaces its row.
    @discardableResult
    func addStatementImport(_ x: StatementImport) -> Int64 {
        write {
            var s = x
            if let same = statementImports.values.first(where: { $0.accountKey == x.accountKey && $0.fileName == x.fileName && $0.fromDay == x.fromDay && $0.toDay == x.toDay }) {
                s.id = same.id
            } else if s.id <= 0 || statementImports[s.id] != nil { s.id = nextId(statementImports) }
            statementImports[s.id] = s; dirtyStmt.insert(s.id)
            return s.id
        }
    }

    /// An account's imported statements, newest period first.
    func statementImports(for accountKey: String) -> [StatementImport] {
        statementImports.values.filter { $0.accountKey == accountKey }
            .sorted { ($0.toDay ?? 0, $0.id) > ($1.toDay ?? 0, $1.id) }
    }

    func isKept(_ txnId: Int64) -> Bool { !reconKept.isEmpty && records(of: txnId).contains { reconKept.contains($0.p.rawHash) } }

    /// "Keep": the transaction is right even though the statement doesn't show it.
    func setKept(_ txnId: Int64, _ kept: Bool) {
        write {
            for r in records(of: txnId) { if kept { reconKept.insert(r.p.rawHash) } else { reconKept.remove(r.p.rawHash) } }
            dirtyReconKV = true
        }
    }

    /// A transaction and its records as they were, for Undo of Move / Mark failed.
    struct TxnState {
        fileprivate let generation: Int
        let txn: TxnEntity
        let records: [RecordEntity]
    }

    /// "Move to account…": the transaction and its records belong to `last4` from now on.
    @discardableResult
    func moveTxn(_ id: Int64, toLast4 last4: String) -> TxnState? {
        guard let t = txns[id] else { return nil }
        let before = TxnState(generation: generation, txn: t, records: records(of: id))
        write {
            for var r in before.records { r.p.accountLast4 = last4; putRec(r) }
            refresh(id)
            applyRulesAfterIngest()
        }
        return before
    }

    /// "Mark as failed/reversed": the money never moved. Kind FAILED on the records too, so a later
    /// merge doesn't bring the old kind back; excluded from totals.
    @discardableResult
    func markFailed(_ id: Int64) -> TxnState? {
        guard let t = txns[id] else { return nil }
        let before = TxnState(generation: generation, txn: t, records: records(of: id))
        write {
            for var r in before.records { r.p.kind = .FAILED; putRec(r) }
            refresh(id)
            if var u = txns[id] { u.excluded = true; putTxn(u) }
        }
        return before
    }

    /// Undo of Move / Mark failed.
    @discardableResult
    func restore(_ s: TxnState) -> Bool {
        guard s.generation == generation, txns[s.txn.id] != nil else { return false }
        write {
            for r in s.records where records[r.id]?.txnId == s.txn.id { putRec(r) }
            putTxn(s.txn)
            applyRulesAfterIngest()
        }
        return true
    }

    /// "Add manually" for a statement row the import skipped: a statement row of its own (it goes
    /// through the matcher like any row), so the statement's balance check closes.
    @discardableResult
    func addStatementRow(_ line: String, statement s: StatementImport, amountPaise: Int64, direction: Direction, day: Int64) -> Outcome {
        let l4 = s.accountKey.map(AccountKeys.last4).map { String($0.suffix(4)) }
        let ts = EpochDay.ms(day, hour: StatementImporter.STATEMENT_HOUR, zone: zone)
        return ingest(StatementImporter.record(fileName: s.fileName, desc: line, amount: amountPaise, direction: direction, ts: ts,
                                               ref: nil, accountLast4: l4, balance: nil, rowText: line))
    }

    /// "Accept difference": a manual adjustment on the account so the balance chain closes.
    /// Category OTHER (locked), excluded from spending, never matched with other records.
    @discardableResult
    func addAdjustment(accountLast4: String, amountPaise: Int64, direction: Direction, timestamp: Int64) -> Int64 {
        write {
            let raw = "\(Reconcile.ADJUSTMENT_NOTE) · \(UUID().uuidString)"
            let r = ParsedRecord(source: .MANUAL, sender: "you", timestamp: timestamp, amountPaise: amountPaise, direction: direction,
                                 accountLast4: accountLast4, counterparty: Reconcile.ADJUSTMENT_NOTE, rawHash: raw.sha256(),
                                 raw: Reconcile.ADJUSTMENT_NOTE, timeKnown: false)
            let id = newTxn(r)
            if var t = txns[id] {
                t.category = .OTHER; t.categoryLocked = true; t.excluded = true; t.note = Reconcile.ADJUSTMENT_NOTE
                putTxn(t)
            }
            applyRulesAfterIngest()
            return id
        }
    }

    // MARK: whole-store operations

    struct Snapshot {
        var txns: [TxnEntity]; var records: [RecordEntity]; var overrides: [String: Category]; var budgets: [String: Int64]
        var cardEvents: [CardEvent] = []
        var dismissals: [Dismissal] = []
        var deletedHashes: [String: Int64] = [:]
        var accounts: [AccountRow] = []
        var selfIds: [SelfId] = []
        var reconciliations: [Reconciliation] = []
        var statementImports: [StatementImport] = []
        var aiRecords: [String: Int64] = [:]
        var merchantPairs: [MerchantPair] = []
        var mergeReasons: [MergeReason] = []
    }

    var snapshot: Snapshot {
        Snapshot(txns: txns.values.sorted { $0.id < $1.id }, records: records.values.sorted { $0.id < $1.id }, overrides: overrides, budgets: budgets,
                 cardEvents: cardEvents.values.sorted { $0.id < $1.id },
                 dismissals: dismissals.values.sorted { $0.key < $1.key }, deletedHashes: deletedHashes,
                 accounts: accountRows.values.sorted { $0.key < $1.key }, selfIds: selfIds.values.sorted { $0.value < $1.value },
                 reconciliations: reconciliations.values.sorted { ($0.accountKey, $0.throughDay) < ($1.accountKey, $1.throughDay) },
                 statementImports: statementImports.values.sorted { $0.id < $1.id }, aiRecords: aiRecords,
                 merchantPairs: merchantPairs.values.sorted { ($0.a, $0.b) < ($1.a, $1.b) },
                 mergeReasons: mergeReasons.values.sorted { $0.recordHash < $1.recordHash })
    }

    /// Replaces all data (backup restore).
    func replaceAll(with s: Snapshot) throws {
        try store?.clearAll()
        txns = [:]; records = [:]; reviews = [:]; unparsed = [:]; cardEvents = [:]; dismissals = [:]; deletedHashes = [:]
        accountRows = [:]; selfIds = [:]
        reconciliations = [:]; statementImports = [:]; reconKept = []; reconCleared = [:]; reconTouched = []; aiRecords = [:]; merchantPairs = [:]; mergeReasons = [:]
        rebuildIndexes()
        resetSession()
        write {
            for p in s.merchantPairs { merchantPairs[p.key] = p; dirtyPairs.insert(p.key) }
            for (h, t) in s.aiRecords { aiRecords[h] = t; dirtyAI.insert(h) }
            for x in s.mergeReasons { putReason(x) }
            for t in s.txns { putTxn(t) }
            for r in s.records { putRec(r) }
            for e in s.cardEvents { cardEvents[e.id] = e; dirtyCard.insert(e.id) }
            for d in s.dismissals { dismissals[d.key] = d; dirtyDismissal.insert(d.key) }
            for (h, t) in s.deletedHashes { deletedHashes[h] = t; dirtyDeletedHash.insert(h) }
            overrides = s.overrides; budgets = s.budgets; dirtyKV = true
            for a in s.accounts { accountRows[a.key] = a; dirtyAccount.insert(a.key) }
            for x in s.selfIds { selfIds[x.value] = x; dirtySelfId.insert(x.value) }
            bookCache = nil
            // A backup from an app without the account rules (or from Android) gets them applied.
            _ = applyRulesLocked(scope: nil)
            dirtyRulesVersion = true
            // Last, so restoring the transactions doesn't clear the marks.
            for x in s.statementImports { statementImports[x.id] = x; dirtyStmt.insert(x.id) }
            for r in s.reconciliations { let id = Self.reconId(r.accountKey, r.throughDay); reconciliations[id] = r; dirtyRecon[id] = r }
            dirtyReconKV = true
        }
    }

    func wipe() throws {
        try store?.clearAll()
        txns = [:]; records = [:]; reviews = [:]; unparsed = [:]; overrides = [:]; budgets = [:]; cardEvents = [:]
        dismissals = [:]; deletedHashes = [:]; accountRows = [:]; selfIds = [:]
        reconciliations = [:]; statementImports = [:]; reconKept = []; reconCleared = [:]; reconTouched = []; aiRecords = [:]; merchantPairs = [:]; mergeReasons = [:]
        rebuildIndexes()
        resetSession()
        version += 1
    }

    private func resetSession() {
        generation += 1
        txnFloor = 0; recFloor = 0; revFloor = 0
    }
}
