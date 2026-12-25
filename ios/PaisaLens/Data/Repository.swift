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
        let today = EpochDay.from(ms: Clock.nowMs(), zone: zone)
        dismissals = [:]
        for d in try s.allDismissals() {
            // Expired "Skip this time" rows are pruned.
            if d.isActive(today: today) { dismissals[d.key] = d } else { try s.deleteDismissal(d.key) }
        }
        version += 1
    }

    /// Called when protected data goes away (phone locked): drop the file handle, keep memory.
    func detachStore() { store?.close(); store = nil }

    func attach(_ s: SQLiteStore) throws { store = s; try load() }

    // MARK: change tracking

    private var dirtyTxn = Set<Int64>(), dirtyRec = Set<Int64>(), dirtyRev = Set<Int64>(), dirtyUnp = Set<Int64>(), dirtyCard = Set<Int64>()
    private var deletedTxn = Set<Int64>()
    private var dirtyDismissal = Set<String>(), dirtyDeletedHash = Set<String>()
    private var dirtyKV = false
    /// Ids handed out this session never go below these, so a deleted id isn't reused before Undo.
    private var txnFloor: Int64 = 0, recFloor: Int64 = 0, revFloor: Int64 = 0
    /// Bumped by restore and wipe; an undo token from before is void.
    private var generation = 0

    private func putTxn(_ t: TxnEntity) {
        if let old = txns[t.id] { unindexTxn(old) }
        txns[t.id] = t; indexTxn(t); dirtyTxn.insert(t.id)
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
    private func deleteTxn(_ id: Int64) {
        if let old = txns[id] { unindexTxn(old) }
        txns[id] = nil; deletedTxn.insert(id)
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
    private var maxTxnId: Int64 = 0, maxRecId: Int64 = 0, maxRevId: Int64 = 0

    private func indexTxn(_ t: TxnEntity) {
        txnIdsByAmount[t.amountPaise, default: []].insert(t.id)
        maxTxnId = max(maxTxnId, t.id)
    }
    private func unindexTxn(_ t: TxnEntity) {
        txnIdsByAmount[t.amountPaise]?.remove(t.id)
        if txnIdsByAmount[t.amountPaise]?.isEmpty == true { txnIdsByAmount[t.amountPaise] = nil }
    }
    private func indexRec(_ r: RecordEntity) {
        recIdsByTxn[r.txnId, default: []].insert(r.id)
        recHashCount[r.p.rawHash, default: 0] += 1
        if let ref = r.p.ref { txnIdsByRecRef[ref, default: [:]][r.txnId, default: 0] += 1 }
        if r.p.source == .SMS { smsRecIdsByText[r.p.raw.collapseSpaces(), default: []].insert(r.id) }
        maxRecId = max(maxRecId, r.id)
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
    }
    private func rebuildIndexes() {
        recIdsByTxn = [:]; recHashCount = [:]; txnIdsByRecRef = [:]; txnIdsByAmount = [:]; smsRecIdsByText = [:]
        maxTxnId = 0; maxRecId = 0; maxRevId = reviews.keys.max() ?? 0
        for t in txns.values { indexTxn(t) }
        for r in records.values { indexRec(r) }
    }

    #if DEBUG
    /// Tests: the indexes agree with a full scan.
    func indexesConsistent() -> Bool {
        var byTxn: [Int64: Set<Int64>] = [:], hashes: [String: Int] = [:], byAmount: [Int64: Set<Int64>] = [:]
        for r in records.values { byTxn[r.txnId, default: []].insert(r.id); hashes[r.p.rawHash, default: 0] += 1 }
        for t in txns.values { byAmount[t.amountPaise, default: []].insert(t.id) }
        return byTxn == recIdsByTxn && hashes == recHashCount && byAmount == txnIdsByAmount
    }
    #endif

    /// Runs `body` and persists everything it touched in one SQLite transaction.
    private func write<T>(_ body: () -> T) -> T {
        writing += 1
        let result = body()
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
                }
            } catch {
                NSLog("PaisaLens: write failed: \(error.localizedDescription)")
            }
        }
        dirtyTxn = []; dirtyRec = []; dirtyRev = []; dirtyUnp = []; dirtyCard = []; deletedTxn = []; dirtyKV = false
        dirtyDismissal = []; dirtyDeletedHash = []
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
    var views: [TxnView] { cached("views") { allTxns.map { $0.toView() } } }
    func records(of txnId: Int64) -> [RecordEntity] {
        (recIdsByTxn[txnId] ?? []).compactMap { records[$0] }.sorted { $0.p.timestamp != $1.p.timestamp ? $0.p.timestamp < $1.p.timestamp : $0.id < $1.id }
    }
    var openReviews: [ReviewEntity] { reviews.values.filter { !$0.resolved }.sorted { $0.id > $1.id } }
    var openUnparsed: [UnparsedEntity] { unparsed.values.filter { !$0.dismissed }.sorted { $0.timestamp > $1.timestamp } }
    var allCardEvents: [CardEvent] { cardEvents.values.sorted { $0.timestamp != $1.timestamp ? $0.timestamp < $1.timestamp : $0.id < $1.id } }
    var countsBySource: [Source: Int] { records.values.reduce(into: [:]) { $0[$1.p.source, default: 0] += 1 } }

    // MARK: ingest

    @discardableResult
    func ingest(_ record: ParsedRecord) -> Outcome { write { ingestLocked(record) } }

    @discardableResult
    func ingestAll(_ list: [ParsedRecord]) -> [Outcome: Int] {
        write {
            var counts: [Outcome: Int] = [:]
            // Oldest first so live records come before later statement rows of the same day.
            for r in list.enumerated().sorted(by: { $0.element.timestamp != $1.element.timestamp ? $0.element.timestamp < $1.element.timestamp : $0.offset < $1.offset }) {
                counts[ingestLocked(r.element), default: 0] += 1
            }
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
        if DeletedPayments.matches(record, ghosts, zone: zone) { return .DUPLICATE }
        let window: Int64 = 2 * 86_400_000
        let nr = record.ref.map(Matcher.normRef)
        let near = (txnIdsByAmount[record.amountPaise] ?? []).compactMap { txns[$0] }.filter { abs($0.timestamp - record.timestamp) <= window }
        let byRefIds = nr.map { ref in Set((txnIdsByRecRef[ref] ?? [:]).keys) } ?? []
        var ids = Set(near.map(\.id)); ids.formUnion(byRefIds)
        let cands = ids.sorted().compactMap { id -> Matcher.Candidate? in
            guard let t = txns[id] else { return nil }
            return Matcher.Candidate(txnId: t.id, amountPaise: t.amountPaise, direction: t.direction, kind: t.kind,
                                     timestamp: t.timestamp, records: records(of: t.id).map { $0.p })
        }
        switch Matcher.decide(record, cands, zone: zone) {
        case .duplicate: return .DUPLICATE
        case .new: _ = newTxn(record); return .ADDED
        case .merge(let txnId, _):
            putRec(.from(id: max(maxRecId, recFloor) + 1, txnId: txnId, record))
            refresh(txnId)
            return .MERGED
        case .link(let otherId, let type):
            let id = newTxn(record)
            guard let other = txns[otherId], let mine = txns[id] else { return .ADDED }
            switch type {
            case .TRANSFER:
                var m = mine, o = other
                m.transferPeerId = o.id; if !m.categoryLocked { m.category = .TRANSFER }
                o.transferPeerId = m.id; if !o.categoryLocked { o.category = .TRANSFER }
                putTxn(m); putTxn(o)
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

    private func newTxn(_ r: ParsedRecord) -> Int64 {
        let id = max(maxTxnId, txnFloor) + 1
        putTxn(TxnEntity(id: id, amountPaise: r.amountPaise, direction: r.direction, kind: r.kind, channel: r.channel,
                         timestamp: r.timestamp, counterparty: r.counterparty,
                         category: Categorizer.categorize(r.counterparty, r.direction, r.kind, overrides: overrides),
                         accountLast4: r.accountLast4, ref: r.ref.map(Matcher.normRef), timeKnown: r.timeKnown))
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
        if !t.categoryLocked { t.category = Categorizer.categorize(name, t.direction, kind, isTransfer: t.transferPeerId != nil, overrides: overrides) }
        putTxn(t)
    }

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
                    if let cp = other.counterparty, Similarity.key(cp) == key { var o = other; o.category = category; putTxn(o) }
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
            let id = max(maxTxnId, txnFloor) + 1
            putTxn(TxnEntity(id: id, amountPaise: p.amountPaise, direction: p.direction, kind: p.kind, channel: p.channel,
                             timestamp: p.timestamp, counterparty: p.counterparty,
                             category: Categorizer.categorize(p.counterparty, p.direction, p.kind, overrides: overrides),
                             accountLast4: p.accountLast4, ref: p.ref, timeKnown: p.timeKnown))
            var moved = r; moved.txnId = id; putRec(moved)
            refresh(old)
        }
    }

    func resolveReview(_ reviewId: Int64, accept: Bool) {
        write {
            guard var review = reviews[reviewId] else { return }
            if accept, var a = txns[review.otherTxnId], var b = txns[review.txnId] {
                if review.asTransfer {
                    a.transferPeerId = b.id; a.category = .TRANSFER
                    b.transferPeerId = a.id; b.category = .TRANSFER
                    putTxn(a); putTxn(b)
                } else {
                    for var r in records(of: b.id) { r.txnId = a.id; putRec(r) }
                    deleteTxn(b.id)
                    for var rv in reviews.values where !rv.resolved && (rv.txnId == b.id || rv.otherTxnId == b.id) { rv.resolved = true; putRev(rv) }
                    refresh(a.id)
                }
            }
            review.resolved = true
            putRev(review)
        }
    }

    // MARK: card events

    /// Stores a credit-card statement / limit alert. Returns false for a duplicate: the same raw
    /// message, or the same text handed over twice (Shortcut with and without Sender, live and
    /// pasted), which gives a different hash. A statement is the same when card, total and due
    /// date match; a limit snapshot when card, type and amount match within 36 hours.
    @discardableResult
    func addCardEvent(_ e: CardEvent) -> Bool { write { addCardEventLocked(e) } }

    @discardableResult
    func addCardEvents(_ list: [CardEvent]) -> Int { write { list.filter { addCardEventLocked($0) }.count } }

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
                    if !u.categoryLocked && u.category == .TRANSFER {
                        u.category = Categorizer.categorize(u.counterparty, u.direction, u.kind, isTransfer: false, overrides: overrides)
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
            return DeletedTxns(generation: generation, txns: gone, records: recs, reviews: revs, links: links, hashes: added)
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

    // MARK: whole-store operations

    struct Snapshot {
        var txns: [TxnEntity]; var records: [RecordEntity]; var overrides: [String: Category]; var budgets: [String: Int64]
        var cardEvents: [CardEvent] = []
        var dismissals: [Dismissal] = []
        var deletedHashes: [String: Int64] = [:]
    }

    var snapshot: Snapshot {
        Snapshot(txns: txns.values.sorted { $0.id < $1.id }, records: records.values.sorted { $0.id < $1.id }, overrides: overrides, budgets: budgets,
                 cardEvents: cardEvents.values.sorted { $0.id < $1.id },
                 dismissals: dismissals.values.sorted { $0.key < $1.key }, deletedHashes: deletedHashes)
    }

    /// Replaces all data (backup restore).
    func replaceAll(with s: Snapshot) throws {
        try store?.clearAll()
        txns = [:]; records = [:]; reviews = [:]; unparsed = [:]; cardEvents = [:]; dismissals = [:]; deletedHashes = [:]
        rebuildIndexes()
        resetSession()
        write {
            for t in s.txns { putTxn(t) }
            for r in s.records { putRec(r) }
            for e in s.cardEvents { cardEvents[e.id] = e; dirtyCard.insert(e.id) }
            for d in s.dismissals { dismissals[d.key] = d; dirtyDismissal.insert(d.key) }
            for (h, t) in s.deletedHashes { deletedHashes[h] = t; dirtyDeletedHash.insert(h) }
            overrides = s.overrides; budgets = s.budgets; dirtyKV = true
        }
    }

    func wipe() throws {
        try store?.clearAll()
        txns = [:]; records = [:]; reviews = [:]; unparsed = [:]; overrides = [:]; budgets = [:]; cardEvents = [:]
        dismissals = [:]; deletedHashes = [:]
        rebuildIndexes()
        resetSession()
        version += 1
    }

    private func resetSession() {
        generation += 1
        txnFloor = 0; recFloor = 0; revFloor = 0
    }
}
