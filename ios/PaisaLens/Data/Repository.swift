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
        unparsed = Dictionary(uniqueKeysWithValues: try s.all("unparsed", as: UnparsedEntity.self).map { ($0.id, $0) })
        overrides = try s.value("overrides", as: [String: Category].self) ?? [:]
        budgets = try s.value("budgets", as: [String: Int64].self) ?? [:]
        cardEvents = Dictionary(uniqueKeysWithValues: try s.allCardEvents().map { ($0.id, $0) })
        version += 1
    }

    /// Called when protected data goes away (phone locked): drop the file handle, keep memory.
    func detachStore() { store?.close(); store = nil }

    func attach(_ s: SQLiteStore) throws { store = s; try load() }

    // MARK: change tracking

    private var dirtyTxn = Set<Int64>(), dirtyRec = Set<Int64>(), dirtyRev = Set<Int64>(), dirtyUnp = Set<Int64>(), dirtyCard = Set<Int64>()
    private var deletedTxn = Set<Int64>()
    private var dirtyKV = false

    private func putTxn(_ t: TxnEntity) { txns[t.id] = t; dirtyTxn.insert(t.id) }
    private func putRec(_ r: RecordEntity) { records[r.id] = r; dirtyRec.insert(r.id) }
    private func putRev(_ r: ReviewEntity) { reviews[r.id] = r; dirtyRev.insert(r.id) }
    private func deleteTxn(_ id: Int64) { txns[id] = nil; deletedTxn.insert(id) }

    /// Runs `body` and persists everything it touched in one SQLite transaction.
    private func write<T>(_ body: () -> T) -> T {
        let result = body()
        if let s = store {
            do {
                try s.transaction {
                    for id in dirtyTxn { if let t = txns[id] { try s.put("txn", id: id, t) } }
                    for id in deletedTxn where txns[id] == nil { try s.delete("txn", id: id) }
                    for id in dirtyRec { if let r = records[id] { try s.put("record", id: id, r) } else { try s.delete("record", id: id) } }
                    for id in dirtyRev { if let r = reviews[id] { try s.put("review", id: id, r) } }
                    for id in dirtyUnp { if let u = unparsed[id] { try s.put("unparsed", id: id, u) } }
                    for id in dirtyCard { if let e = cardEvents[id] { try s.putCardEvent(e) } }
                    if dirtyKV { try s.setValue("overrides", overrides); try s.setValue("budgets", budgets) }
                }
            } catch {
                NSLog("PaisaLens: write failed: \(error.localizedDescription)")
            }
        }
        dirtyTxn = []; dirtyRec = []; dirtyRev = []; dirtyUnp = []; dirtyCard = []; deletedTxn = []; dirtyKV = false
        version += 1
        return result
    }

    private func nextId<V>(_ d: [Int64: V]) -> Int64 { (d.keys.max() ?? 0) + 1 }

    // MARK: queries

    var allTxns: [TxnEntity] { txns.values.sorted { $0.timestamp != $1.timestamp ? $0.timestamp > $1.timestamp : $0.id > $1.id } }
    var views: [TxnView] { allTxns.map { $0.toView() } }
    func records(of txnId: Int64) -> [RecordEntity] {
        records.values.filter { $0.txnId == txnId }.sorted { $0.p.timestamp != $1.p.timestamp ? $0.p.timestamp < $1.p.timestamp : $0.id < $1.id }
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

    private func hashExists(_ h: String) -> Bool { records.values.contains { $0.p.rawHash == h } }

    /// A pasted message and the same message captured by the Shortcut have different senders and
    /// timestamps, so the matcher would keep both when there's no reference number. Same for one SMS
    /// handed over by two automations, one with the Sender field and one without.
    private func isSameMessageSeen(_ r: ParsedRecord) -> Bool {
        guard r.source == .SMS else { return false }
        let text = r.raw.collapseSpaces()
        let wild: Set<String> = [SmsParser.PASTE_SENDER, SmsParser.UNKNOWN_SENDER]
        return records.values.contains { e in
            guard e.p.source == .SMS, e.p.sender != r.sender, wild.contains(e.p.sender) || wild.contains(r.sender) else { return false }
            let pasted = e.p.sender == SmsParser.PASTE_SENDER || r.sender == SmsParser.PASTE_SENDER
            let window: Int64 = pasted ? 36 * 3_600_000 : Matcher.NEAR_DUP_WINDOW_MS
            return abs(e.p.timestamp - r.timestamp) <= window && e.p.raw.collapseSpaces() == text
        }
    }

    private func ingestLocked(_ record: ParsedRecord) -> Outcome {
        if hashExists(record.rawHash) || isSameMessageSeen(record) { return .DUPLICATE }
        let window: Int64 = 2 * 86_400_000
        let nr = record.ref.map(Matcher.normRef)
        let near = txns.values.filter { $0.amountPaise == record.amountPaise && abs($0.timestamp - record.timestamp) <= window }
        let byRefIds = nr.map { ref in Set(records.values.filter { $0.p.ref == ref }.map(\.txnId)) } ?? []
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
            putRec(.from(id: nextId(records), txnId: txnId, record))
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
            putRev(ReviewEntity(id: nextId(reviews), txnId: id, otherTxnId: otherId, asTransfer: asTransfer, score: score))
            return .ASKED
        }
    }

    private func newTxn(_ r: ParsedRecord) -> Int64 {
        let id = nextId(txns)
        putTxn(TxnEntity(id: id, amountPaise: r.amountPaise, direction: r.direction, kind: r.kind, channel: r.channel,
                         timestamp: r.timestamp, counterparty: r.counterparty,
                         category: Categorizer.categorize(r.counterparty, r.direction, r.kind, overrides: overrides),
                         accountLast4: r.accountLast4, ref: r.ref.map(Matcher.normRef), timeKnown: r.timeKnown))
        putRec(.from(id: nextId(records), txnId: id, r))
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
            let id = nextId(txns)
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
            if e.type == .STATEMENT { return o.dueDate == e.dueDate && o.minDuePaise == e.minDuePaise && abs(o.timestamp - e.timestamp) <= 45 * 86_400_000 }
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

    /// Delete a transaction the user added by hand (bank-sourced ones are excluded instead, so they
    /// don't come back on the next import).
    func deleteManual(_ txnId: Int64) {
        write {
            let recs = records(of: txnId)
            guard !recs.isEmpty, recs.allSatisfy({ $0.p.source == .MANUAL }) else { return }
            for r in recs { records[r.id] = nil; dirtyRec.insert(r.id) }
            deleteTxn(txnId)
        }
    }

    // MARK: whole-store operations

    struct Snapshot {
        var txns: [TxnEntity]; var records: [RecordEntity]; var overrides: [String: Category]; var budgets: [String: Int64]
        var cardEvents: [CardEvent] = []
    }

    var snapshot: Snapshot {
        Snapshot(txns: txns.values.sorted { $0.id < $1.id }, records: records.values.sorted { $0.id < $1.id }, overrides: overrides, budgets: budgets,
                 cardEvents: cardEvents.values.sorted { $0.id < $1.id })
    }

    /// Replaces all data (backup restore).
    func replaceAll(with s: Snapshot) throws {
        try store?.clearAll()
        txns = [:]; records = [:]; reviews = [:]; unparsed = [:]; cardEvents = [:]
        write {
            for t in s.txns { putTxn(t) }
            for r in s.records { putRec(r) }
            for e in s.cardEvents { cardEvents[e.id] = e; dirtyCard.insert(e.id) }
            overrides = s.overrides; budgets = s.budgets; dirtyKV = true
        }
    }

    func wipe() throws {
        try store?.clearAll()
        txns = [:]; records = [:]; reviews = [:]; unparsed = [:]; overrides = [:]; budgets = [:]; cardEvents = [:]
        version += 1
    }
}
