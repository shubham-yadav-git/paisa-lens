import XCTest
@testable import PaisaLens

/// Port of MatcherTest.kt.
final class MatcherTests: XCTestCase {
    let zone = TimeZone(identifier: "Asia/Kolkata")!
    let t0: Int64 = 1_766_570_400_000 // 2025-12-24 15:30 IST
    let min: Int64 = 60_000

    func rec(_ source: Source, _ amount: Int64, _ dir: Direction, _ ts: Int64, ref: String? = nil, acct: String? = nil,
             who: String? = nil, kind: Kind = .PAYMENT, raw: String? = nil, sender: String = "X") -> ParsedRecord {
        let r = raw ?? "\(source.rawValue) \(amount) \(ts) \(ref ?? "null") \(who ?? "null")"
        return ParsedRecord(source: source, sender: sender, timestamp: ts, amountPaise: amount, direction: dir, kind: kind, channel: .UPI,
                            ref: ref, accountLast4: acct, counterparty: who, balancePaise: nil, rawHash: rawHashOf(source, sender, ts, r), raw: r)
    }

    func cand(_ id: Int64, _ r: ParsedRecord...) -> Matcher.Candidate {
        Matcher.Candidate(txnId: id, amountPaise: r[0].amountPaise, direction: r[0].direction, kind: r[0].kind, timestamp: r[0].timestamp, records: r)
    }

    func testSameRefMergesAcrossSources() {
        let sms = rec(.SMS, 45000, .DEBIT, t0, ref: "436512345678", acct: "1234", who: "SWIGGY")
        let stmt = rec(.STATEMENT, 45000, .DEBIT, t0 + 3 * 3_600_000, ref: "436512345678")
        XCTAssertEqual(Matcher.decide(stmt, [cand(1, sms)], zone: zone), .merge(txnId: 1, score: 100))
    }

    func testSameRefSameSourceStillMerges() {
        let a = rec(.SMS, 45000, .DEBIT, t0, ref: "436512345678", sender: "AD-HDFCBK")
        let b = rec(.SMS, 45000, .DEBIT, t0 + min, ref: "436512345678", sender: "AD-HDFCUP")
        XCTAssertEqual(Matcher.decide(b, [cand(1, a)], zone: zone), .merge(txnId: 1, score: 100))
    }

    func testSameRefOppositeDirectionIsTransferNotMerge() {
        let debit = rec(.SMS, 1000000, .DEBIT, t0, ref: "436512345678", acct: "1234")
        let credit = rec(.SMS, 1000000, .CREDIT, t0 + min, ref: "436512345678", acct: "9876")
        XCTAssertEqual(Matcher.decide(credit, [cand(1, debit)], zone: zone), .link(txnId: 1, type: .TRANSFER))
    }

    func testReversalWithSameRefOffsets() {
        let debit = rec(.SMS, 30000, .DEBIT, t0, ref: "436512345690")
        let rev = rec(.SMS, 30000, .CREDIT, t0 + 30 * min, ref: "436512345690", kind: .REVERSAL)
        XCTAssertEqual(Matcher.decide(rev, [cand(1, debit)], zone: zone), .link(txnId: 1, type: .OFFSET))
    }

    func testSmsAndNotificationWithoutRefMerge() {
        let sms = rec(.SMS, 25000, .DEBIT, t0, acct: "1234", who: "swiggy8@ybl")
        let notif = rec(.NOTIFICATION, 25000, .DEBIT, t0 + min, who: "Swiggy")
        let d = Matcher.decide(notif, [cand(1, sms)], zone: zone)
        guard case .merge(let id, _) = d else { return XCTFail("\(d)") }
        XCTAssertEqual(id, 1)
    }

    func testTwoRealChaiPaymentsSameSourceStayTwo() {
        let a = rec(.NOTIFICATION, 2000, .DEBIT, t0, who: "Chai Point", raw: "Paid ₹20 to Chai Point#1")
        let b = rec(.NOTIFICATION, 2000, .DEBIT, t0 + 3 * min, who: "Chai Point", raw: "Paid ₹20 to Chai Point#2")
        XCTAssertEqual(Matcher.decide(b, [cand(1, a)], zone: zone), .new)
    }

    func testSecondChaiNotificationAfterMergedPairIsNew() {
        let sms1 = rec(.SMS, 2000, .DEBIT, t0, acct: "1234", who: "CHAI POINT")
        let n1 = rec(.NOTIFICATION, 2000, .DEBIT, t0, who: "Chai Point")
        let sms2 = rec(.SMS, 2000, .DEBIT, t0 + 2 * min, acct: "1234", who: "CHAI POINT", raw: "second")
        XCTAssertEqual(Matcher.decide(sms2, [cand(1, sms1, n1)], zone: zone), .new)
    }

    func testDifferentRefsNeverMerge() {
        let a = rec(.SMS, 2000, .DEBIT, t0, ref: "111111111111")
        let b = rec(.STATEMENT, 2000, .DEBIT, t0, ref: "222222222222")
        XCTAssertEqual(Matcher.decide(b, [cand(1, a)], zone: zone), .new)
    }

    func testDifferentAccountsNeverMerge() {
        let a = rec(.SMS, 50000, .DEBIT, t0, acct: "1234", who: "AMAZON")
        let b = rec(.NOTIFICATION, 50000, .DEBIT, t0 + min, acct: "9999", who: "Amazon")
        if case .merge = Matcher.decide(b, [cand(1, a)], zone: zone) { XCTFail("merged") }
    }

    func testOutsideTimeWindowIsNew() {
        let a = rec(.SMS, 50000, .DEBIT, t0, who: "AMAZON")
        let b = rec(.NOTIFICATION, 50000, .DEBIT, t0 + 30 * min, who: "Amazon")
        XCTAssertEqual(Matcher.decide(b, [cand(1, a)], zone: zone), .new)
    }

    func testStatementSameDayWithoutNameAsks() {
        let sms = rec(.SMS, 50000, .DEBIT, t0, acct: "1234", who: "AMAZON")
        let stmt = rec(.STATEMENT, 50000, .DEBIT, t0 - 3 * 3_600_000)
        guard case .ask = Matcher.decide(stmt, [cand(1, sms)], zone: zone) else { return XCTFail() }
    }

    func testStatementWithMatchingNameMerges() {
        let sms = rec(.SMS, 50000, .DEBIT, t0, acct: "1234", who: "AMAZON")
        let stmt = rec(.STATEMENT, 50000, .DEBIT, t0 - 3 * 3_600_000, acct: "1234", who: "AMAZON PAY INDIA")
        guard case .merge = Matcher.decide(stmt, [cand(1, sms)], zone: zone) else { return XCTFail() }
    }

    func testTieBetweenCandidatesAsks() {
        let a = rec(.SMS, 2000, .DEBIT, t0, who: "CHAI", raw: "a")
        let b = rec(.SMS, 2000, .DEBIT, t0, who: "CHAI", raw: "b")
        let n = rec(.NOTIFICATION, 2000, .DEBIT, t0 + min, who: "Chai")
        guard case .ask = Matcher.decide(n, [cand(1, a), cand(2, b)], zone: zone) else { return XCTFail() }
    }

    func testExactRawDuplicate() {
        let a = rec(.SMS, 2000, .DEBIT, t0)
        XCTAssertEqual(Matcher.decide(a, [cand(1, a)], zone: zone), .duplicate)
    }

    func testSmsRedeliveryWithinMinutesIsDuplicate() {
        let a = rec(.SMS, 2000, .DEBIT, t0, raw: "same text", sender: "AD-HDFCBK")
        let b = rec(.SMS, 2000, .DEBIT, t0 + min, raw: "same text", sender: "AD-HDFCBK")
        XCTAssertEqual(Matcher.decide(b, [cand(1, a)], zone: zone), .duplicate)
    }

    func testSelfTransferWithoutRefIsSuggested() {
        let debit = rec(.SMS, 1000000, .DEBIT, t0, acct: "1234")
        let credit = rec(.SMS, 1000000, .CREDIT, t0 + min, acct: "9876")
        let d = Matcher.decide(credit, [cand(1, debit)], zone: zone)
        guard case .ask(_, _, let asTransfer) = d, asTransfer else { return XCTFail("\(d)") }
    }

    func testOrderLinksToPaymentAtSameShop() {
        let pay = rec(.SMS, 129900, .DEBIT, t0, acct: "5678", who: "AMAZON")
        let order = rec(.ORDER, 129900, .DEBIT, t0 + 5 * 3_600_000, who: "Amazon.in")
        guard case .merge = Matcher.decide(order, [cand(1, pay)], zone: zone) else { return XCTFail() }
        let otherShop = rec(.ORDER, 129900, .DEBIT, t0 + 5 * 3_600_000, who: "Flipkart")
        XCTAssertEqual(Matcher.decide(otherShop, [cand(1, pay)], zone: zone), .new)
    }

    func testFailedRecordNeverMerges() {
        let a = rec(.SMS, 30000, .DEBIT, t0, ref: "436512345691")
        let f = rec(.NOTIFICATION, 30000, .DEBIT, t0, ref: "436512345691", kind: .FAILED)
        XCTAssertEqual(Matcher.decide(f, [cand(1, a)], zone: zone), .new)
    }
}
