import Foundation

// Duplicate evidence beyond amount and time (docs/specs/smarter-duplicates.md). Pure and exact:
// the matcher asks, the repository supplies what only the whole history knows.

/// Reference numbers of different kinds say nothing about each other.
enum RefFamily: Equatable {
    /// UPI RRN / UTR (9–12 digits once leading zeros are dropped), PhonePe transaction ID
    /// (T + digits), card authorisation code (6 characters). `other`: anything else.
    case rrn, phonepe, auth, other

    private static let PHONEPE = Rx(#"^T\d{15,}$"#)
    private static let RRN = Rx(#"^\d{9,12}$"#)
    private static let AUTH = Rx(#"^(?=[A-Z0-9]*\d)[A-Z0-9]{6}$"#)

    /// `ref` already normalised (`Matcher.normRef`).
    static func of(_ ref: String) -> RefFamily {
        if PHONEPE.contains(ref) { return .phonepe }
        if RRN.contains(ref) { return .rrn }
        if AUTH.contains(ref) { return .auth }
        return .other
    }

    /// True when the two differing references prove two different payments: the same kind, or a
    /// kind we don't recognise (which keeps the older, stricter behaviour).
    static func conflicts(_ a: String, _ b: String) -> Bool {
        if a == b { return false }
        let x = of(a), y = of(b)
        return x == y || x == .other || y == .other
    }
}

/// What account balances say about two records of the same amount and direction.
enum BalanceVerdict: Equatable {
    /// The same balance after the movement, or the balance chain moved once: one payment.
    case same
    /// Balances differ by exactly the amount, or the chain moved twice: two payments.
    case two
    case unknown
}

/// Everything the matcher may consult besides the records themselves.
struct DuplicateEvidence {
    var aliases: MerchantAliases = .shared
    /// Pairs the user confirmed are one merchant.
    var learned: Set<MerchantPair.Key> = []
    /// Pairs the user said were not the same payment (for that amount and day).
    var different: [MerchantPair.Key: MerchantPair] = [:]
    /// The account's balance chain around a record and a candidate (the repository knows it).
    var chain: (ParsedRecord, Matcher.Candidate) -> BalanceVerdict = { _, _ in .unknown }
    /// The same amount went back the other way between the two: equal balances prove nothing.
    var reversedBetween: (ParsedRecord, Matcher.Candidate) -> Bool = { _, _ in false }
    /// Pick the closest of several identical copies (the count check). Off for deleted-payment
    /// ghosts: they are never used up, so one would swallow every identical row.
    var pairOneToOne = true
}

enum BalanceEvidence {
    /// Balances printed by the two sides, on the same account (linked cards included).
    static func direct(_ r: ParsedRecord, _ c: Matcher.Candidate, book: AccountBook) -> BalanceVerdict {
        guard let b = r.balancePaise, let a = r.accountLast4 else { return .unknown }
        var same = false
        for o in c.records {
            guard let ob = o.balancePaise, let oa = o.accountLast4, book.same(a, oa) else { continue }
            if abs(ob - b) == r.amountPaise { return .two }
            if ob == b { same = true }
        }
        return same ? .same : .unknown
    }

    /// `before` / `after`: balances reported either side of the pair. `otherNet`: every other known
    /// movement on the account in between (credits − debits).
    static func chain(before: Int64, after: Int64, otherNet: Int64, amountPaise: Int64, direction: Direction) -> BalanceVerdict {
        let moved = (after - before) - otherNet
        let mine = direction == .DEBIT ? -moved : moved
        if mine == amountPaise { return .same }
        if mine == 2 * amountPaise { return .two }
        return .unknown
    }
}
