import Foundation

// Dismiss and hide (docs/specs/dismiss-delete.md §2, §3). Stored in the `dismissals` table; the
// money-assistant functions take a `DismissalSet` and leave out what the user dismissed.

enum DismissalKind: String, Codable, CaseIterable {
    /// One Upcoming occurrence; the key includes the expected day.
    case SKIP
    /// "Not a regular bill": a merchant (or card bill) gone from Upcoming and reminders for good.
    case NOT_BILL
    case HIDE_ACCOUNT
    case HIDE_CARD
}

struct Dismissal: Codable, Equatable, Identifiable {
    var key: String
    var kind: DismissalKind
    /// Last epoch day the dismissal applies; nil = forever. SKIP: occurrence day + 7.
    var untilEpochDay: Int64?
    var createdAt: Int64
    var id: String { key }

    func isActive(today: Int64) -> Bool { untilEpochDay.map { today <= $0 } ?? true }
}

enum DismissalKeys {
    static let SKIP_DAYS: Int64 = 7

    static func account(_ last4: String) -> String { "acct:\(last4)" }
    static func card(_ last4: String) -> String { "card:\(last4)" }
    /// The recurring merchant key, as used by recurring detection.
    static func merchant(_ name: String) -> String { Similarity.key(name) }
    /// SKIP key: "<item key>@<expected epoch day>", e.g. "netflix@20820", "card:4002@20820".
    static func skip(_ itemKey: String, day: Int64) -> String { "\(itemKey)@\(day)" }

    /// Splits a SKIP key back into item key and day.
    static func parseSkip(_ key: String) -> (itemKey: String, day: Int64)? {
        guard let at = key.lastIndex(of: "@"), let day = Int64(key[key.index(after: at)...]) else { return nil }
        return (String(key[..<at]), day)
    }

    /// "acct:1234" / "card:1234" → "1234".
    static func last4(_ key: String) -> String? {
        guard let c = key.firstIndex(of: ":") else { return nil }
        return String(key[key.index(after: c)...])
    }
}

/// Active dismissals, looked up by kind. Expired SKIP rows are ignored.
struct DismissalSet: Equatable {
    private(set) var skips = Set<String>()
    private(set) var notBills = Set<String>()
    private(set) var hiddenAccounts = Set<String>()
    private(set) var hiddenCards = Set<String>()

    static let none = DismissalSet()

    init() {}

    init(_ list: [Dismissal], today: Int64) {
        for d in list where d.isActive(today: today) {
            switch d.kind {
            case .SKIP: skips.insert(d.key)
            case .NOT_BILL: notBills.insert(d.key)
            case .HIDE_ACCOUNT: if let l = DismissalKeys.last4(d.key) { hiddenAccounts.insert(l) }
            case .HIDE_CARD: if let l = DismissalKeys.last4(d.key) { hiddenCards.insert(l) }
            }
        }
    }

    func hidesAccount(_ last4: String) -> Bool { hiddenAccounts.contains(last4) }
    func hidesCard(_ last4: String) -> Bool { hiddenCards.contains(last4) }

    /// Whether an Upcoming item / bill reminder for `itemKey` due on `day` is dismissed.
    func hidesBill(_ itemKey: String, day: Int64) -> Bool {
        notBills.contains(itemKey) || skips.contains(DismissalKeys.skip(itemKey, day: day))
    }

    func hides(_ u: UpcomingItem) -> Bool {
        if let l4 = u.cardLast4, hidesCard(l4) { return true }
        return hidesBill(u.dismissKey, day: u.dueDay)
    }
}
