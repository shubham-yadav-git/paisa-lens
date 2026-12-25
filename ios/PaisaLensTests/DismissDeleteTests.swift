import XCTest
@testable import PaisaLens

/// docs/specs/dismiss-delete.md: deleting transactions (tombstones, undo, links), dismissing
/// Upcoming items, hiding accounts and cards, backup keys.
@MainActor
final class DismissDeleteTests: XCTestCase {
    var dir: URL!

    override func setUp() async throws {
        dir = FileManager.default.temporaryDirectory.appendingPathComponent("pl-dd-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    }

    override func tearDown() async throws { try? FileManager.default.removeItem(at: dir) }

    func makeRepo() throws -> Repository {
        try Repository(store: try SQLiteStore(url: dir.appendingPathComponent("db.sqlite")))
    }

    let t0: Int64 = 1_766_570_400_000
    let swiggy = "Sent Rs.250.00 From HDFC Bank A/C *1234 To SWIGGY On 24/12/26 Ref 436512345678"
    let zomato = "Sent Rs.300.00 From HDFC Bank A/C *1234 To ZOMATO On 24/12/26 Ref 436512345690"
    let reversal = "Rs.300.00 credited to your A/c XX1234 towards reversal of UPI txn Ref 436512345690"
    let sendSelf = "Sent Rs.10000.00 From HDFC Bank A/C *1234 To SHUBHAM SAVINGS On 24/12/26 Ref 436512399999"
    let receiveSelf = "Rs.10,000.00 credited to A/c XX9876 on 24-12-26 by IMPS UPI Ref 436512399999"

    func sms(_ body: String, _ ts: Int64, sender: String = "AD-HDFCBK") -> ParsedRecord {
        SmsParser.parse(sender: sender, body: body, timestamp: ts).record!
    }

    // MARK: delete + tombstones

    func testDeleteRemovesTxnAndRecordsAndSameSmsStaysDeleted() throws {
        let repo = try makeRepo()
        let r = sms(swiggy, t0)
        repo.ingest(r)
        repo.ingest(sms(zomato, t0 + 3_600_000))
        let id = repo.allTxns.first { $0.amountPaise == 250_00 }!.id
        let d = try XCTUnwrap(repo.deleteTxns([id]))
        XCTAssertEqual(d.count, 1)
        XCTAssertNil(repo.txns[id])
        XCTAssertTrue(repo.records(of: id).isEmpty)
        XCTAssertEqual(repo.txns.count, 1)
        XCTAssertNotNil(repo.deletedHashes[r.rawHash])
        // Live SMS again (Shortcut run twice / spool drain) and the same text pasted.
        XCTAssertEqual(repo.ingest(r), .DUPLICATE)
        if case .added(_, let o) = MessageIngest.logLive(Spool.Item(sender: "AD-HDFCBK", text: swiggy, timestamp: t0), into: repo) {
            XCTAssertEqual(o, .DUPLICATE)
        } else { XCTFail("not parsed") }
        let pasted = MessageIngest.parsePasted(swiggy, now: t0 + 86_400_000)
        XCTAssertEqual(repo.ingestAll(pasted.records)[.DUPLICATE], 1)
        XCTAssertEqual(repo.txns.count, 1)

        // Survives a reopen.
        repo.detachStore()
        let again = try makeRepo()
        XCTAssertNotNil(again.deletedHashes[r.rawHash])
        XCTAssertEqual(again.ingest(r), .DUPLICATE)
        XCTAssertEqual(again.txns.count, 1)
        XCTAssertEqual(again.records.count, 1)
    }

    func testReimportingDeletedStatementRowAddsNothing() throws {
        let repo = try makeRepo()
        let zone = TimeZone(identifier: "Asia/Kolkata")!
        let rows = StatementImporter.import(fileName: "hdfc.csv", content: OtherParsersTests.hdfcCsv, accountLast4: "1234", zone: zone).records
        XCTAssertGreaterThan(rows.count, 1)
        repo.ingestAll(rows)
        let n = repo.txns.count
        let victim = repo.allTxns[0].id
        repo.deleteTxns([victim])
        let c = repo.ingestAll(StatementImporter.import(fileName: "hdfc.csv", content: OtherParsersTests.hdfcCsv, accountLast4: "1234", zone: zone).records)
        XCTAssertEqual(c[.ADDED] ?? 0, 0)
        XCTAssertEqual(repo.txns.count, n - 1)
    }

    func testDeletedPastedMessageStaysDeletedWhenPastedAgain() throws {
        let repo = try makeRepo()
        repo.ingestAll(MessageIngest.parsePasted(swiggy, now: t0).records)
        repo.deleteTxns(repo.txns.keys)
        XCTAssertEqual(repo.ingestAll(MessageIngest.parsePasted(swiggy, now: t0 + 999).records)[.DUPLICATE], 1)
        XCTAssertTrue(repo.txns.isEmpty)
    }

    func testUndoRestoresEverythingAndReingestDedupesNormally() throws {
        let repo = try makeRepo()
        let r = sms(swiggy, t0)
        repo.ingest(r)
        let t = repo.allTxns[0]
        repo.setCategory(t.id, .SHOPPING, applyToMerchant: false)
        repo.setNote(t.id, "team lunch")
        let before = repo.txns[t.id]!
        let recsBefore = repo.records(of: t.id)
        let d = repo.deleteTxns([t.id])!
        XCTAssertTrue(repo.undoDelete(d))
        XCTAssertEqual(repo.txns[t.id], before)
        XCTAssertEqual(repo.records(of: t.id), recsBefore)
        XCTAssertTrue(repo.deletedHashes.isEmpty)
        XCTAssertEqual(repo.ingest(r), .DUPLICATE)
        XCTAssertEqual(repo.txns.count, 1)
        XCTAssertFalse(repo.undoDelete(d), "a second undo does nothing")
        // Persisted.
        repo.detachStore()
        let again = try makeRepo()
        XCTAssertEqual(again.txns[t.id], before)
        XCTAssertEqual(again.records.count, 1)
        XCTAssertTrue(again.deletedHashes.isEmpty)
    }

    func testIdsAreNotReusedBeforeUndo() throws {
        let repo = try makeRepo()
        repo.ingest(sms(zomato, t0))
        repo.ingest(sms(swiggy, t0 + 3_600_000))
        let newest = repo.txns.keys.max()!
        let d = repo.deleteTxns([newest])!
        // A Shortcut message arrives before the user taps Undo.
        repo.ingest(sms("Sent Rs.20.00 From HDFC Bank A/C *1234 To CHAI POINT On 24/12/26", t0 + 7_200_000))
        XCTAssertNotEqual(repo.txns.keys.max(), newest)
        XCTAssertTrue(repo.undoDelete(d))
        XCTAssertEqual(repo.txns.count, 3)
        XCTAssertEqual(repo.txns[newest]?.amountPaise, 250_00)
        XCTAssertEqual(Set(repo.records.keys).count, repo.records.count)
    }

    func testOffsetLinkClearedAndRestored() throws {
        let repo = try makeRepo()
        repo.ingest(sms(zomato, t0))
        XCTAssertEqual(repo.ingest(sms(reversal, t0 + 1_800_000)), .LINKED)
        let credit = repo.allTxns.first { $0.direction == .CREDIT }!
        let debit = try XCTUnwrap(credit.offsetOfId)
        let d = repo.deleteTxns([debit])!
        XCTAssertNil(repo.txns[credit.id]?.offsetOfId)
        XCTAssertEqual(repo.txns[credit.id]?.counterparty, "ZOMATO")
        repo.undoDelete(d)
        XCTAssertEqual(repo.txns[credit.id]?.offsetOfId, debit)
    }

    func testTransferPeerClearedAndRestoredAndBatchDeleteOfPair() throws {
        let repo = try makeRepo()
        repo.ingest(sms(sendSelf, t0))
        repo.ingest(sms(receiveSelf, t0 + 60_000, sender: "AD-SBIINB"))
        let out = repo.allTxns.first { $0.direction == .DEBIT }!
        let peer = try XCTUnwrap(out.transferPeerId, "demo transfer pair should link")
        XCTAssertEqual(out.category, .TRANSFER)
        let d = repo.deleteTxns([peer])!
        XCTAssertNil(repo.txns[out.id]?.transferPeerId)
        XCTAssertNotEqual(repo.txns[out.id]?.category, .TRANSFER, "no longer a transfer: categorised again")
        repo.undoDelete(d)
        XCTAssertEqual(repo.txns[out.id]?.transferPeerId, peer)
        XCTAssertEqual(repo.txns[out.id]?.category, .TRANSFER)
        XCTAssertEqual(repo.txns[peer]?.transferPeerId, out.id)

        // Both halves at once (multi-select), then undo.
        let both = repo.deleteTxns([out.id, peer])!
        XCTAssertEqual(both.count, 2)
        XCTAssertTrue(both.links.isEmpty)
        XCTAssertTrue(repo.txns.isEmpty)
        repo.undoDelete(both)
        XCTAssertEqual(repo.txns[out.id]?.transferPeerId, peer)
        XCTAssertEqual(repo.txns[peer]?.transferPeerId, out.id)
    }

    func testReviewsMentioningDeletedTxnAreRemovedForGood() throws {
        let repo = try makeRepo()
        let zone = TimeZone(identifier: "Asia/Kolkata")!
        let day = StatementImporter.Day(year: 2026, month: 12, day: 24)
        repo.ingest(sms("Spent Rs.899 On HDFC Bank Card 1234 At MYNTRA On 2026-12-24", day.timestamp(hour: 16, zone: zone), sender: "BZ-HDFCBK"))
        let csv = "Date,Narration,Withdrawal Amt.,Deposit Amt.\n24/12/2026,ECOM PUR 9876 ONLINE,899.00,\n"
        XCTAssertEqual(repo.ingest(StatementImporter.import(fileName: "s.csv", content: csv, accountLast4: "1234", zone: zone).records[0]), .ASKED)
        let review = repo.openReviews[0]
        let d = repo.deleteTxns([review.txnId])!
        XCTAssertTrue(repo.reviews.isEmpty)
        repo.undoDelete(d)
        XCTAssertEqual(repo.openReviews.map(\.id), [review.id])
        repo.deleteTxns([review.otherTxnId])
        XCTAssertTrue(repo.reviews.isEmpty)
        repo.detachStore()
        XCTAssertTrue(try makeRepo().reviews.isEmpty, "deleted review rows don't come back on relaunch")
    }

    func testRestoreAndWipeVoidPendingUndo() throws {
        let repo = try makeRepo()
        repo.ingest(sms(swiggy, t0))
        let d = repo.deleteTxns(repo.txns.keys)!
        try repo.wipe()
        XCTAssertTrue(repo.deletedHashes.isEmpty)
        XCTAssertFalse(repo.undoDelete(d))
        XCTAssertTrue(repo.txns.isEmpty)
    }

    // MARK: dismissals: storage

    func testDismissalsPersistAndExpiredSkipsArePruned() throws {
        let repo = try makeRepo()
        let today = EpochDay.from(ms: Clock.nowMs(), zone: repo.zone)
        repo.dismiss("netflix", kind: .NOT_BILL)
        repo.dismiss(DismissalKeys.skip("airtel", day: today - 10), kind: .SKIP, untilEpochDay: today - 3)
        repo.dismiss(DismissalKeys.skip("jiofiber", day: today + 2), kind: .SKIP, untilEpochDay: today + 9)
        repo.dismiss("acct:1234", kind: .HIDE_ACCOUNT)
        repo.detachStore()
        let again = try makeRepo()
        XCTAssertEqual(Set(again.dismissals.keys), ["netflix", "jiofiber@\(today + 2)", "acct:1234"])
        XCTAssertEqual(again.dismissals["jiofiber@\(today + 2)"]?.untilEpochDay, today + 9)
        XCTAssertNil(again.dismissals["netflix"]?.untilEpochDay)
        again.restoreDismissal("netflix")
        again.detachStore()
        XCTAssertNil(try makeRepo().dismissals["netflix"])
    }

    func testDismissReturnsPreviousForUndo() throws {
        let repo = try makeRepo()
        XCTAssertNil(repo.dismiss("card:4002", kind: .NOT_BILL))
        let prev = repo.dismiss("card:4002", kind: .HIDE_CARD)
        XCTAssertEqual(prev?.kind, .NOT_BILL)
        repo.setDismissal("card:4002", prev)
        XCTAssertEqual(repo.dismissals["card:4002"]?.kind, .NOT_BILL)
    }

    // MARK: dismissals: filtering

    let zone = TimeZone(identifier: "Asia/Kolkata")!
    let DAY: Int64 = 86_400_000
    var now: Int64 { EpochDay.ms(EpochDay.of(year: 2026, month: 12, day: 25), hour: 12, zone: zone) }
    var today: Int64 { EpochDay.of(year: 2026, month: 12, day: 25) }

    var viewId: Int64 = 0
    func view(_ merchant: String, _ amount: Int64, _ ts: Int64) -> TxnView {
        viewId += 1
        return TxnView(id: viewId, amountPaise: amount, direction: .DEBIT, kind: .PAYMENT, category: .BILLS, merchant: merchant, timestamp: ts)
    }

    func card(_ last4: String, due: Int64, remaining: Int64 = 5_000_00) -> CardSummary {
        CardSummary(last4: last4, issuer: "Axis",
                    statement: CardEvent(cardLast4: last4, issuer: "Axis", type: .STATEMENT, amountPaise: remaining, dueDate: due, timestamp: now - 5 * DAY, rawHash: last4),
                    status: .due, paidPaise: 0, remainingPaise: remaining, daysLeft: Int(due - today), cycleSpendPaise: 0,
                    creditLimitPaise: nil, availableLimitPaise: nil, utilisation: nil)
    }

    /// Netflix due in 3 days, Spotify in 5, card ••5566 in 4.
    func upcomingFixture() -> (rec: [Recurring], views: [TxnView], cards: [CardSummary]) {
        var views: [TxnView] = []
        for k in 0..<4 { views.append(view("NETFLIX", 649_00, now - Int64(27 + 30 * k) * DAY)) }
        for k in 0..<4 { views.append(view("SPOTIFY", 119_00, now - Int64(25 + 30 * k) * DAY)) }
        return (Insights(zone: zone).recurring(views), views, [card("5566", due: today + 4)])
    }

    func items(_ d: DismissalSet, at: Int64? = nil) -> [UpcomingItem] {
        let f = upcomingFixture()
        return Upcoming.items(recurring: f.rec, txns: f.views, cards: f.cards, now: at ?? now, zone: zone, dismissed: d)
    }

    func set(_ list: [Dismissal], today day: Int64? = nil) -> DismissalSet { DismissalSet(list, today: day ?? today) }
    func dm(_ key: String, _ kind: DismissalKind, until: Int64? = nil) -> Dismissal { Dismissal(key: key, kind: kind, untilEpochDay: until, createdAt: 1) }

    func testUpcomingKeys() {
        let all = items(.none)
        XCTAssertEqual(Set(all.map(\.dismissKey)), ["netflix", "spotify", "card:5566"])
    }

    func testSkipHidesOnlyThatOccurrenceAndExpires() throws {
        let all = items(.none)
        let netflix = try XCTUnwrap(all.first { $0.title == "NETFLIX" })
        let skip = dm(DismissalKeys.skip(netflix.dismissKey, day: netflix.dueDay), .SKIP, until: netflix.dueDay + 7)
        XCTAssertEqual(skip.key, "netflix@\(netflix.dueDay)")
        XCTAssertEqual(items(set([skip])).map(\.title).sorted(), ["Axis card ••5566", "SPOTIFY"])
        // A different expected day (the next occurrence) is not skipped.
        XCTAssertFalse(set([skip]).hidesBill("netflix", day: netflix.dueDay + 30))
        // Active through day + 7 (the last day Upcoming keeps an overdue item), gone on day + 8.
        XCTAssertTrue(set([skip], today: netflix.dueDay + 7).hidesBill("netflix", day: netflix.dueDay))
        XCTAssertFalse(set([skip], today: netflix.dueDay + 8).hidesBill("netflix", day: netflix.dueDay))
        // Skip a card bill occurrence: no reminders for it either.
        let c = card("5566", due: today + 4)
        let cardSkip = dm(DismissalKeys.skip("card:5566", day: today + 4), .SKIP, until: today + 11)
        XCTAssertFalse(ReminderPlan.plan(cards: [c], upcoming: [], now: now, zone: zone).isEmpty)
        XCTAssertTrue(ReminderPlan.plan(cards: [c], upcoming: [], now: now, zone: zone, dismissed: set([cardSkip])).isEmpty)
        XCTAssertFalse(items(set([cardSkip])).contains { $0.isCardBill })
    }

    func testNotABillRemovesMerchantAndItsReminders() {
        let d = set([dm("netflix", .NOT_BILL)])
        let left = items(d)
        XCTAssertFalse(left.contains { $0.title == "NETFLIX" })
        XCTAssertTrue(left.contains { $0.title == "SPOTIFY" })
        let all = items(.none)
        let before = ReminderPlan.plan(cards: [], upcoming: all, now: now, zone: zone)
        XCTAssertTrue(before.contains { $0.id.contains("netflix") })
        let after = ReminderPlan.plan(cards: [], upcoming: all, now: now, zone: zone, dismissed: d)
        XCTAssertFalse(after.contains { $0.id.contains("netflix") })
        // Card bill marked "not a regular bill": gone from Upcoming and card reminders.
        let c = set([dm("card:5566", .NOT_BILL)])
        XCTAssertFalse(items(c).contains { $0.isCardBill })
        XCTAssertTrue(ReminderPlan.plan(cards: [card("5566", due: today + 4)], upcoming: [], now: now, zone: zone, dismissed: c).isEmpty)
    }

    func testHiddenCardGoneFromUpcomingAndReminders() {
        let d = set([dm("card:5566", .HIDE_CARD)])
        XCTAssertTrue(d.hidesCard("5566"))
        XCTAssertFalse(items(d).contains { $0.isCardBill })
        XCTAssertTrue(ReminderPlan.plan(cards: [card("5566", due: today + 4)], upcoming: [], now: now, zone: zone, dismissed: d).isEmpty)
    }

    func testHiddenAccountGoneFromBalancesAndNetWorth() {
        func rec(_ sender: String, _ last4: String, _ bal: Int64) -> ParsedRecord {
            ParsedRecord(source: .SMS, sender: sender, timestamp: now - DAY, amountPaise: 100, direction: .DEBIT, channel: .UPI,
                         accountLast4: last4, balancePaise: bal, rawHash: UUID().uuidString, raw: "")
        }
        let recs = [rec("AD-HDFCBK", "1234", 40_000_00), rec("JD-KOTAKB", "3321", 12_000_00), rec("VM-PLUXEE", "8899", 1_960_00)]
        let b = Balances.compute(records: recs, cardDuesPaise: 2_000_00, hiddenAccounts: ["3321", "8899"], now: now)
        XCTAssertEqual(b.accounts.map(\.last4), ["1234"])
        XCTAssertTrue(b.mealCards.isEmpty)
        XCTAssertEqual(b.netWorthPaise, 38_000_00)
        XCTAssertNil(Balances.compute(records: recs, hiddenAccounts: ["1234", "3321"], now: now).netWorthPaise)
    }

    /// AppModel wiring: a hidden card leaves cards, net worth and Upcoming; its limit "Bal" still
    /// isn't shown as a bank balance. A hidden account leaves balances and net worth.
    func testAppModelHideCardAndAccount() throws {
        let model = AppModel.shared
        let repo = model.repo
        try repo.wipe()
        defer { try? repo.wipe(); model.status = nil; model.undo = nil }
        let real = Clock.nowMs()
        let due = EpochDay.from(ms: real, zone: .current) + 3
        repo.addCardEvent(CardEvent(cardLast4: "5566", issuer: "Axis", type: .STATEMENT, amountPaise: 10_000_00, dueDate: due, timestamp: real - 2 * DAY, rawHash: "st"))
        repo.ingest(ParsedRecord(source: .SMS, sender: "AD-HDFCBK", timestamp: real - DAY, amountPaise: 100, direction: .DEBIT, channel: .UPI,
                                 accountLast4: "1234", balancePaise: 50_000_00, rawHash: "b1", raw: "bank"))
        repo.ingest(ParsedRecord(source: .SMS, sender: "AD-AXISBK", timestamp: real - DAY + 1, amountPaise: 200, direction: .DEBIT, channel: .CARD,
                                 accountLast4: "5566", balancePaise: 99_000_00, rawHash: "c1", raw: "card"))
        XCTAssertEqual(model.balances(cards: model.cardSummaries).netWorthPaise, 40_000_00)
        XCTAssertTrue(model.upcoming(cards: model.cardSummaries).contains { $0.cardLast4 == "5566" })

        model.hideCard("5566")
        XCTAssertTrue(model.cardSummaries.isEmpty)
        XCTAssertEqual(model.allCardSummaries.count, 1)
        let bal = model.balances(cards: model.cardSummaries)
        XCTAssertEqual(bal.accounts.map(\.last4), ["1234"], "a hidden card's limit is not a bank balance")
        XCTAssertEqual(bal.netWorthPaise, 50_000_00)
        XCTAssertFalse(model.upcoming(cards: model.cardSummaries).contains { $0.cardLast4 == "5566" })
        XCTAssertEqual(model.hiddenCount(.cards), 1)
        XCTAssertEqual(model.dismissalTitle(model.hidden(.cards)[0]), "Axis ••5566")
        // Undo from the toast.
        model.undo?.perform()
        XCTAssertEqual(model.cardSummaries.count, 1)

        model.hideAccount("1234")
        XCTAssertTrue(model.balances(cards: model.cardSummaries).accounts.isEmpty)
        XCTAssertNil(model.balances(cards: model.cardSummaries).netWorthPaise)
        model.showAgain(model.hidden(.accounts)[0])
        XCTAssertEqual(model.balances(cards: model.cardSummaries).accounts.map(\.last4), ["1234"])

        // Delete + undo through the model.
        let id = repo.allTxns[0].id
        model.deleteTxns([id])
        XCTAssertNil(repo.txns[id])
        XCTAssertEqual(model.status, "Transaction deleted")
        model.undo?.perform()
        XCTAssertNotNil(repo.txns[id])
    }

    // MARK: backup

    func testBackupRoundTripWithDismissalsAndTombstones() throws {
        let repo = try makeRepo()
        let r = sms(swiggy, t0)
        repo.ingest(r)
        repo.deleteTxns(repo.txns.keys, now: 1_000)
        repo.dismiss("netflix@20820", kind: .SKIP, untilEpochDay: 99_999, now: 2_000)
        repo.dismiss("acct:1234", kind: .HIDE_ACCOUNT, now: 3_000)
        let json = try Backup.json(repo.snapshot)
        let root = try JSONSerialization.jsonObject(with: json) as! [String: Any]
        let ds = root["dismissals"] as! [[String: Any]]
        XCTAssertEqual(Set(ds.map { $0["k"] as! String }), ["netflix@20820", "acct:1234"])
        let skip = ds.first { $0["k"] as! String == "netflix@20820" }!
        XCTAssertEqual(skip["kind"] as? String, "SKIP")
        XCTAssertEqual((skip["u"] as? NSNumber)?.int64Value, 99_999)
        XCTAssertEqual((skip["t"] as? NSNumber)?.int64Value, 2_000)
        XCTAssertTrue(ds.first { $0["k"] as! String == "acct:1234" }!["u"] is NSNull)
        let hs = root["deletedHashes"] as! [[String: Any]]
        XCTAssertTrue(hs.contains { $0["h"] as? String == r.rawHash && ($0["t"] as? NSNumber)?.int64Value == 1_000 })

        let file = try Backup.export(repo, passphrase: "pass phrase")
        let other = try Repository(store: try SQLiteStore(url: dir.appendingPathComponent("other.sqlite")))
        try Backup.restore(file, passphrase: "pass phrase", into: other)
        XCTAssertEqual(other.dismissals, repo.dismissals)
        XCTAssertEqual(other.deletedHashes, repo.deletedHashes)
        XCTAssertEqual(other.ingest(r), .DUPLICATE)
        XCTAssertTrue(other.txns.isEmpty)

        // An older backup without the keys restores with none.
        let old = try JSONSerialization.data(withJSONObject: ["version": 1, "txns": [], "records": []])
        let snap = try Backup.snapshot(fromJSON: old)
        XCTAssertTrue(snap.dismissals.isEmpty)
        XCTAssertTrue(snap.deletedHashes.isEmpty)
    }

    func testWipeClearsDismissalsAndTombstones() throws {
        let repo = try makeRepo()
        repo.ingest(sms(swiggy, t0))
        repo.deleteTxns(repo.txns.keys)
        repo.dismiss("netflix", kind: .NOT_BILL)
        try repo.wipe()
        XCTAssertTrue(repo.dismissals.isEmpty)
        repo.detachStore()
        let again = try makeRepo()
        XCTAssertTrue(again.dismissals.isEmpty)
        XCTAssertTrue(again.deletedHashes.isEmpty)
        XCTAssertEqual(again.ingest(sms(swiggy, t0)), .ADDED)
    }
}
