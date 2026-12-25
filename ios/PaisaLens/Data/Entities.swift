import Foundation

/// A real money movement. One or more `RecordEntity`s describe it.
struct TxnEntity: Codable, Equatable, Identifiable {
    var id: Int64
    var amountPaise: Int64
    var direction: Direction
    var kind: Kind
    var channel: Channel
    var timestamp: Int64
    var counterparty: String?
    var category: Category
    /// True once the user picked the category; automatic re-categorisation leaves it alone.
    var categoryLocked: Bool = false
    var accountLast4: String?
    var ref: String?
    var timeKnown: Bool
    var excluded: Bool = false
    /// Id of the other side of a transfer between the user's own accounts.
    var transferPeerId: Int64? = nil
    /// For refunds / reversals: id of the payment they offset.
    var offsetOfId: Int64? = nil
    var note: String? = nil

    var displayName: String { Categorizer.displayName(counterparty) }

    func toView(book: AccountBook = .empty) -> TxnView {
        TxnView(id: id, amountPaise: amountPaise, direction: direction, kind: kind, category: category,
                merchant: displayName, timestamp: timestamp, channel: channel, timeKnown: timeKnown, excluded: excluded, accountLast4: accountLast4,
                notMine: book.isNotMine(accountLast4), accountName: book.displayName(accountLast4))
    }
}

/// One raw observation (SMS, statement row, order, manual entry).
struct RecordEntity: Codable, Equatable, Identifiable {
    var id: Int64
    var txnId: Int64
    var p: ParsedRecord

    func toParsed() -> ParsedRecord { p }

    static func from(id: Int64, txnId: Int64, _ r: ParsedRecord) -> RecordEntity {
        var c = r
        c.ref = r.ref.map(Matcher.normRef)
        return RecordEntity(id: id, txnId: txnId, p: c)
    }
}

/// Why a record joined the others of its transaction, recorded at merge time (table `merge_reasons`,
/// backup key "mergeReasons"; docs/specs/explain-transaction.md). One row per joined record.
struct MergeReason: Codable, Equatable {
    /// The joined record's rawHash.
    var recordHash: String
    /// The rawHash of the record that showed it was the same payment.
    var withHash: String?
    var code: Matcher.MergeCode
    var createdAt: Int64
}

/// "Are these the same payment?" / "Is this a transfer between your accounts?"
struct ReviewEntity: Codable, Equatable, Identifiable {
    var id: Int64
    var txnId: Int64
    var otherTxnId: Int64
    var asTransfer: Bool
    var score: Int
    var resolved: Bool = false
}

/// Bank-like message that no template understood, shown so the user can see what was skipped.
struct UnparsedEntity: Codable, Equatable, Identifiable {
    var id: Int64
    var sender: String
    var timestamp: Int64
    var body: String
    var rawHash: String
    var dismissed: Bool = false
}
