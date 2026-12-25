import Foundation

/// Messages handed over by the "Log bank message" Shortcut.
///
/// Bank SMS usually arrive while the phone is locked, when the NSFileProtectionComplete database
/// can't be opened. So the intent parses the text in memory, drops OTPs / promos / personal
/// messages without writing anything, and writes each remaining message as its own small file in
/// a `completeUnlessOpen` folder (creatable while locked). The app drains the folder into the
/// database as soon as protected data is available.
struct Spool {
    struct Item: Codable, Equatable {
        var sender: String?
        var text: String
        var timestamp: Int64
        /// Set for items from the "Log email" Shortcut (absent in older spool files).
        var subject: String? = nil
        var isEmail: Bool? = nil
    }

    let dir: URL

    init(dir: URL) { self.dir = dir }

    static func `default`() throws -> Spool { Spool(dir: try Storage.spoolDirectory()) }

    func add(_ item: Item) throws {
        let data = try JSONEncoder().encode(item)
        let name = "\(item.timestamp)-\(UUID().uuidString).json"
        try data.write(to: dir.appendingPathComponent(name), options: [.atomic, .completeFileProtectionUnlessOpen])
    }

    var pendingCount: Int {
        ((try? FileManager.default.contentsOfDirectory(atPath: dir.path)) ?? []).filter { $0.hasSuffix(".json") }.count
    }

    /// Reads every spooled message (oldest first), hands it to `handle`, then deletes the file.
    /// Files that can't be read yet (phone locked) stay for the next drain.
    @discardableResult
    func drain(_ handle: (Item) -> Void) -> Int {
        let fm = FileManager.default
        let files = ((try? fm.contentsOfDirectory(at: dir, includingPropertiesForKeys: nil)) ?? [])
            .filter { $0.pathExtension == "json" }
            .sorted { $0.lastPathComponent < $1.lastPathComponent }
        var n = 0
        for f in files {
            guard let data = try? Data(contentsOf: f) else { continue }
            if let item = try? JSONDecoder().decode(Item.self, from: data) { handle(item); n += 1 }
            try? fm.removeItem(at: f)
        }
        return n
    }

    func clear() {
        let fm = FileManager.default
        for f in (try? fm.contentsOfDirectory(at: dir, includingPropertiesForKeys: nil)) ?? [] { try? fm.removeItem(at: f) }
    }
}

/// What happens to one message, used by the intent, paste and spool drain.
enum MessageIngest {
    /// `.card`: no transaction, but a credit-card statement or limit alert was stored.
    enum Result: Equatable { case added(ParsedRecord, Repository.Outcome), card(CardEvent), unparsed, ignored }

    /// CardAlerts for a message that may have no sender. A personal sender (phone number, contact
    /// name) is refused, as in `SmsParser.parseUnattributed`.
    static func cardEvent(sender: String?, body: String, timestamp: Int64, fallbackSender: String = SmsParser.UNKNOWN_SENDER) -> CardEvent? {
        let s = sender?.trimmed ?? ""
        if !s.isEmpty { return SmsParser.isBusinessSender(s) ? CardAlerts.parse(sender: s, body: body, timestamp: timestamp) : nil }
        return CardAlerts.parse(sender: fallbackSender, body: body, timestamp: timestamp)
    }

    /// Shortcut path: real receive time, optional sender.
    @MainActor
    static func logLive(_ item: Spool.Item, into repo: Repository) -> Result {
        if item.isEmail == true {
            // Emails never go to review: anything not clearly a transaction is dropped.
            guard let r = EmailParser.parse(sender: item.sender, subject: item.subject, body: item.text, timestamp: item.timestamp) else { return .ignored }
            return .added(r, repo.ingest(r))
        }
        // Card statements are ignored by SmsParser, so CardAlerts must see every message first.
        let card = cardEvent(sender: item.sender, body: item.text, timestamp: item.timestamp)
        if let card { repo.addCardEvent(card) }
        switch SmsParser.parseUnattributed(sender: item.sender, body: item.text, timestamp: item.timestamp) {
        case .parsed(let r): return .added(r, repo.ingest(r))
        case .unparsed:
            // A statement isn't a transaction; anything else not understood still goes to Skipped.
            if let card, card.type == .STATEMENT { return .card(card) }
            repo.addUnparsed(sender: item.sender ?? SmsParser.UNKNOWN_SENDER, timestamp: item.timestamp, body: item.text)
            return .unparsed
        case .ignored: return card.map { .card($0) } ?? .ignored
        }
    }

    /// Paste path: one or many messages; the date comes from the text when it has one.
    /// The hash ignores the paste time, so pasting the same messages again adds nothing.
    static func parsePasted(_ text: String, now: Int64 = Clock.nowMs(), zone: TimeZone = .current) -> (records: [ParsedRecord], unparsed: [String], ignored: Int, cards: [CardEvent]) {
        var recs: [ParsedRecord] = [], unp: [String] = [], ign = 0, cards: [CardEvent] = []
        for msg in MessageText.split(text) {
            let dated = MessageText.date(in: msg, zone: zone, now: now)
            let ts = dated?.ts ?? now
            let result = SmsParser.parseUnattributed(sender: nil, body: msg, timestamp: ts, fallbackSender: SmsParser.PASTE_SENDER)
            if var card = cardEvent(sender: nil, body: msg, timestamp: ts, fallbackSender: SmsParser.PASTE_SENDER) {
                card.rawHash = rawHashOf(.SMS, SmsParser.PASTE_SENDER, 0, msg.collapseSpaces())
                // A statement's only date is usually its due date, which isn't when it was sent:
                // place it 15 days before the due date so payments made before it still count.
                if card.type == .STATEMENT, let due = card.dueDate, dated == nil || EpochDay.from(ms: card.timestamp, zone: zone) >= due {
                    card.timestamp = min(now, EpochDay.ms(due - 15, hour: StatementImporter.STATEMENT_HOUR, zone: zone))
                }
                cards.append(card)
                if case .ignored = result { continue }
                if card.type == .STATEMENT && result.record == nil { continue }
            }
            switch result {
            case .parsed(var r):
                r.timeKnown = dated?.timeKnown ?? false
                r.rawHash = rawHashOf(.SMS, SmsParser.PASTE_SENDER, 0, msg.collapseSpaces())
                recs.append(r)
            case .unparsed, .ignored:
                var wasUnparsed = false; if case .unparsed = result { wasUnparsed = true }
                // A payment-app confirmation ("Paid ₹250 to Swiggy") or an order email.
                if let n = NotificationParser.parse(packageName: "com.phonepe.app", title: nil, text: msg, timestamp: ts, notificationKey: "paste") {
                    var r = n; r.source = .SMS; r.sender = SmsParser.PASTE_SENDER; r.timeKnown = dated?.timeKnown ?? false
                    r.rawHash = rawHashOf(.SMS, SmsParser.PASTE_SENDER, 0, msg.collapseSpaces())
                    recs.append(r)
                } else if let o = OrderParser.parse(msg, timestamp: ts) {
                    recs.append(o)
                } else if wasUnparsed { unp.append(msg) } else { ign += 1 }
            }
        }
        return (recs, unp, ign, cards)
    }
}
