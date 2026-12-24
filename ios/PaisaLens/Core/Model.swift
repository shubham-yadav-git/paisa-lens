import Foundation
import CryptoKit

// Raw values match the Kotlin enum names exactly: raw hashes and backup files depend on them,
// so an Android backup restores on iOS and vice versa.

/// Where a raw record came from.
enum Source: String, Codable, CaseIterable { case SMS, NOTIFICATION, STATEMENT, ORDER, MANUAL }

enum Direction: String, Codable, CaseIterable {
    case DEBIT, CREDIT
    var opposite: Direction { self == .DEBIT ? .CREDIT : .DEBIT }
}

enum Channel: String, Codable, CaseIterable { case UPI, CARD, NETBANKING, ATM, WALLET, OTHER }

/// What the money movement means. Only `.PAYMENT` debits count as spending.
enum Kind: String, Codable, CaseIterable {
    case PAYMENT, REFUND, REVERSAL, FAILED, CASHBACK, BILL_PAYMENT, WALLET_TOPUP, CASH_WITHDRAWAL
}

/// One parsed observation of a money movement. Several records can describe the same transaction.
/// Amounts are always in paise; timestamps are epoch milliseconds (as on Android).
struct ParsedRecord: Equatable, Codable {
    var source: Source
    var sender: String
    var timestamp: Int64
    var amountPaise: Int64
    var direction: Direction
    var kind: Kind = .PAYMENT
    var channel: Channel = .OTHER
    var ref: String? = nil
    var accountLast4: String? = nil
    var counterparty: String? = nil
    var balancePaise: Int64? = nil
    var rawHash: String
    var raw: String
    /// False when only the day is known (statement rows, pasted messages without a time).
    var timeKnown: Bool = true
}

extension String {
    func sha256() -> String {
        SHA256.hash(data: Data(utf8)).map { String(format: "%02x", $0) }.joined()
    }
}

func rawHashOf(_ source: Source, _ sender: String, _ timestamp: Int64, _ text: String) -> String {
    "\(source.rawValue)|\(sender)|\(timestamp)|\(text)".sha256()
}

/// Epoch-millisecond helpers.
enum Clock {
    static func nowMs() -> Int64 { Int64(Date().timeIntervalSince1970 * 1000) }
    static func date(_ ms: Int64) -> Date { Date(timeIntervalSince1970: TimeInterval(ms) / 1000) }
    static func ms(_ d: Date) -> Int64 { Int64((d.timeIntervalSince1970 * 1000).rounded()) }
}

/// java.time.YearMonth equivalent.
struct YearMonth: Hashable, Comparable, Codable, CustomStringConvertible {
    let year: Int
    let month: Int // 1...12

    init(_ year: Int, _ month: Int) {
        let m0 = (year * 12 + (month - 1))
        self.year = Int((Double(m0) / 12).rounded(.down))
        self.month = m0 - self.year * 12 + 1
    }

    static func of(_ ms: Int64, _ zone: TimeZone) -> YearMonth {
        var cal = Calendar(identifier: .gregorian); cal.timeZone = zone
        let c = cal.dateComponents([.year, .month], from: Clock.date(ms))
        return YearMonth(c.year!, c.month!)
    }

    static func now(_ zone: TimeZone = .current) -> YearMonth { of(Clock.nowMs(), zone) }

    func minus(_ n: Int) -> YearMonth { YearMonth(year, month - n) }
    func plus(_ n: Int) -> YearMonth { YearMonth(year, month + n) }

    static func < (a: YearMonth, b: YearMonth) -> Bool { (a.year, a.month) < (b.year, b.month) }

    var description: String { String(format: "%04d-%02d", year, month) }

    var monthName: String {
        let f = DateFormatter(); f.locale = Locale(identifier: "en_US_POSIX")
        return f.monthSymbols[month - 1]
    }
    var label: String { "\(monthName) \(year)" }
}
