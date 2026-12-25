import Foundation
import CryptoKit
import CommonCrypto

/// Encrypted backup file, byte-compatible with the Android app:
/// "PLB1" | salt (16) | nonce (12) | AES-256-GCM ciphertext | tag (16).
/// Key = PBKDF2-HMAC-SHA256(passphrase, salt, 210 000 iterations, 32 bytes).
/// The JSON inside uses the Android field names, so a backup made on Android restores here and back.
enum Backup {
    static let MAGIC = Data("PLB1".utf8)
    static let ITER: UInt32 = 210_000

    enum Failure: LocalizedError {
        case wrongPassphrase
        var errorDescription: String? { "Wrong passphrase or damaged file" }
    }

    static func deriveKey(_ pass: String, salt: Data, iterations: UInt32 = ITER) -> SymmetricKey {
        var key = [UInt8](repeating: 0, count: 32)
        let pw = Array(pass.utf8)
        _ = salt.withUnsafeBytes { s in
            pw.withUnsafeBufferPointer { p in
                CCKeyDerivationPBKDF(CCPBKDFAlgorithm(kCCPBKDF2), p.baseAddress.map { UnsafeRawPointer($0).assumingMemoryBound(to: CChar.self) }, pw.count,
                                     s.bindMemory(to: UInt8.self).baseAddress, salt.count,
                                     CCPseudoRandomAlgorithm(kCCPRFHmacAlgSHA256), iterations, &key, key.count)
            }
        }
        return SymmetricKey(data: key)
    }

    static func encrypt(_ plain: Data, passphrase: String) throws -> Data {
        var salt = Data(count: 16)
        let rc = salt.withUnsafeMutableBytes { SecRandomCopyBytes(kSecRandomDefault, 16, $0.baseAddress!) }
        precondition(rc == errSecSuccess)
        let box = try AES.GCM.seal(plain, using: deriveKey(passphrase, salt: salt))
        return MAGIC + salt + box.combined! // combined = nonce | ciphertext | tag
    }

    static func decrypt(_ file: Data, passphrase: String) throws -> Data {
        let all = Data(file)
        guard all.count >= 4 + 16 + 12 + 16, all.prefix(4) == MAGIC else { throw Failure.wrongPassphrase }
        let salt = all.subdata(in: 4..<20)
        do {
            let box = try AES.GCM.SealedBox(combined: all.subdata(in: 20..<all.count))
            return try AES.GCM.open(box, using: deriveKey(passphrase, salt: salt))
        } catch { throw Failure.wrongPassphrase }
    }

    // MARK: JSON (Android schema)

    private static func n(_ v: Any?) -> Any { v ?? NSNull() }

    static func json(_ s: Repository.Snapshot) throws -> Data {
        let txns: [[String: Any]] = s.txns.map { t in
            ["id": t.id, "a": t.amountPaise, "d": t.direction.rawValue, "k": t.kind.rawValue, "ch": t.channel.rawValue, "t": t.timestamp,
             "cp": n(t.counterparty), "c": t.category.rawValue, "cl": t.categoryLocked, "ac": n(t.accountLast4), "r": n(t.ref),
             "tk": t.timeKnown, "x": t.excluded, "tp": n(t.transferPeerId), "of": n(t.offsetOfId), "n": n(t.note)]
        }
        let recs: [[String: Any]] = s.records.map { r in
            let p = r.p
            return ["id": r.id, "tx": r.txnId, "s": p.source.rawValue, "se": p.sender, "t": p.timestamp, "a": p.amountPaise,
                    "d": p.direction.rawValue, "k": p.kind.rawValue, "ch": p.channel.rawValue, "r": n(p.ref), "ac": n(p.accountLast4),
                    "cp": n(p.counterparty), "b": n(p.balancePaise), "h": p.rawHash, "raw": p.raw, "tk": p.timeKnown]
        }
        // Card events (added with the money-assistant spec; backup version stays 1, older readers
        // ignore the key and older files restore with no card events).
        let cards: [[String: Any]] = s.cardEvents.map { e in
            ["id": e.id, "c": e.cardLast4, "is": e.issuer, "ty": e.type.rawValue, "a": e.amountPaise,
             "m": n(e.minDuePaise), "dd": n(e.dueDate), "t": e.timestamp, "h": e.rawHash]
        }
        // Dismissals and tombstones (dismiss-delete spec): same keys on Android; absent → empty.
        let dismissals: [[String: Any]] = s.dismissals.map { d in
            ["k": d.key, "kind": d.kind.rawValue, "u": n(d.untilEpochDay), "t": d.createdAt]
        }
        let deleted: [[String: Any]] = s.deletedHashes.sorted { $0.key < $1.key }.map { ["h": $0.key, "t": $0.value] }
        // My accounts (my-accounts spec): same keys on Android; absent → empty.
        let accounts: [[String: Any]] = s.accounts.map { a in
            ["k": a.key, "l4": a.last4, "b": n(a.bank), "ty": n(a.type?.rawValue), "n": n(a.nickname), "m": a.mine ? 1 : 0,
             "ln": n(a.linkedTo), "man": a.manual ? 1 : 0, "t": a.createdAt]
        }
        let selfIds: [[String: Any]] = s.selfIds.map { ["v": $0.value, "kind": $0.kind.rawValue, "t": $0.createdAt] }
        // Reconciliation spec: same keys on Android; absent → empty. "st" is the skippedText column (JSON array as text).
        let recons: [[String: Any]] = s.reconciliations.map { ["a": $0.accountKey, "d": $0.throughDay, "c": n($0.closingPaise), "t": $0.createdAt] }
        let imports: [[String: Any]] = s.statementImports.map { x in
            ["id": x.id, "a": n(x.accountKey), "f": x.fileName, "fd": n(x.fromDay), "td": n(x.toDay), "o": n(x.openingPaise),
             "c": n(x.closingPaise), "r": x.rows, "s": x.skipped, "st": x.skippedText, "t": x.importedAt]
        }
        let root: [String: Any] = [
            "version": 1, "txns": txns, "records": recs, "cardEvents": cards,
            "dismissals": dismissals, "deletedHashes": deleted, "accounts": accounts, "selfIds": selfIds,
            "reconciliations": recons, "statementImports": imports,
            // On-device AI spec: hashes of AI-read records (same key on Android; absent → empty).
            "aiRecords": s.aiRecords.sorted { $0.key < $1.key }.map { ["h": $0.key, "t": $0.value] },
            // Smarter-duplicates spec: learned merchant pairs (same key on Android; absent → empty).
            "merchantAliases": s.merchantPairs.map { ["a": $0.a, "b": $0.b, "t": $0.createdAt, "s": $0.same ? 1 : 0, "p": $0.amountPaise, "d": $0.day] },
            // Explain-transaction spec: why records were combined (same key on Android; absent → empty).
            "mergeReasons": s.mergeReasons.map { ["h": $0.recordHash, "w": n($0.withHash), "c": $0.code.rawValue, "t": $0.createdAt] },
            "overrides": s.overrides.sorted { $0.key < $1.key }.map { ["k": $0.key, "c": $0.value.rawValue] },
            "budgets": s.budgets.sorted { $0.key < $1.key }.map { ["k": $0.key, "p": $0.value] },
        ]
        return try JSONSerialization.data(withJSONObject: root)
    }

    struct Malformed: Error {}

    static func snapshot(fromJSON data: Data) throws -> Repository.Snapshot {
        guard let root = try JSONSerialization.jsonObject(with: data) as? [String: Any] else { throw Malformed() }
        func str(_ o: [String: Any], _ k: String) -> String? { o[k] as? String }
        func i64(_ o: [String: Any], _ k: String) -> Int64? { (o[k] as? NSNumber)?.int64Value }
        func bool(_ o: [String: Any], _ k: String) -> Bool { (o[k] as? NSNumber)?.boolValue ?? false }
        func req<T>(_ v: T?) throws -> T { guard let v else { throw Malformed() }; return v }
        let objs = { (k: String) -> [[String: Any]] in root[k] as? [[String: Any]] ?? [] }

        let txns = try objs("txns").map { o in
            TxnEntity(id: try req(i64(o, "id")), amountPaise: try req(i64(o, "a")), direction: try req(Direction(rawValue: str(o, "d") ?? "")),
                      kind: try req(Kind(rawValue: str(o, "k") ?? "")), channel: Channel(rawValue: str(o, "ch") ?? "") ?? .OTHER,
                      timestamp: try req(i64(o, "t")), counterparty: str(o, "cp"), category: Category(rawValue: str(o, "c") ?? "") ?? .OTHER,
                      categoryLocked: bool(o, "cl"), accountLast4: str(o, "ac"), ref: str(o, "r"), timeKnown: bool(o, "tk"),
                      excluded: bool(o, "x"), transferPeerId: i64(o, "tp"), offsetOfId: i64(o, "of"), note: str(o, "n"))
        }
        let recs = try objs("records").map { o in
            RecordEntity(id: try req(i64(o, "id")), txnId: try req(i64(o, "tx")), p: ParsedRecord(
                source: try req(Source(rawValue: str(o, "s") ?? "")), sender: str(o, "se") ?? "", timestamp: try req(i64(o, "t")),
                amountPaise: try req(i64(o, "a")), direction: try req(Direction(rawValue: str(o, "d") ?? "")),
                kind: Kind(rawValue: str(o, "k") ?? "") ?? .PAYMENT, channel: Channel(rawValue: str(o, "ch") ?? "") ?? .OTHER,
                ref: str(o, "r"), accountLast4: str(o, "ac"), counterparty: str(o, "cp"), balancePaise: i64(o, "b"),
                rawHash: try req(str(o, "h")), raw: str(o, "raw") ?? "",
                timeKnown: o["tk"] != nil ? bool(o, "tk") : (str(o, "s") != Source.STATEMENT.rawValue)))
        }
        var overrides: [String: Category] = [:]
        for o in objs("overrides") { if let k = str(o, "k"), let c = Category(rawValue: str(o, "c") ?? "") { overrides[k] = c } }
        var budgets: [String: Int64] = [:]
        for o in objs("budgets") { if let k = str(o, "k"), let p = i64(o, "p") { budgets[k] = p } }
        let cards = objs("cardEvents").compactMap { o -> CardEvent? in
            guard let id = i64(o, "id"), let c = str(o, "c"), let ty = CardEventType(rawValue: str(o, "ty") ?? ""),
                  let a = i64(o, "a"), let t = i64(o, "t"), let h = str(o, "h") else { return nil }
            return CardEvent(id: id, cardLast4: c, issuer: str(o, "is") ?? "Card", type: ty, amountPaise: a,
                             minDuePaise: i64(o, "m"), dueDate: i64(o, "dd"), timestamp: t, rawHash: h)
        }
        let dismissals = objs("dismissals").compactMap { o -> Dismissal? in
            guard let k = str(o, "k"), let kind = DismissalKind(rawValue: str(o, "kind") ?? "") else { return nil }
            return Dismissal(key: k, kind: kind, untilEpochDay: i64(o, "u"), createdAt: i64(o, "t") ?? 0)
        }
        var deleted: [String: Int64] = [:]
        for o in objs("deletedHashes") { if let h = str(o, "h") { deleted[h] = i64(o, "t") ?? 0 } }
        let accounts = objs("accounts").compactMap { o -> AccountRow? in
            guard let k = str(o, "k"), let l4 = str(o, "l4") else { return nil }
            // m / man may be 1/0 or true/false.
            return AccountRow(key: k, last4: l4, bank: str(o, "b"), type: str(o, "ty").flatMap(AccountType.init(rawValue:)), nickname: str(o, "n"),
                              mine: o["m"] == nil || o["m"] is NSNull ? true : bool(o, "m"), linkedTo: str(o, "ln"), manual: bool(o, "man"),
                              createdAt: i64(o, "t") ?? 0)
        }
        let selfIds = objs("selfIds").compactMap { o -> SelfId? in
            guard let v = str(o, "v"), let k = SelfIdKind(rawValue: str(o, "kind") ?? "") else { return nil }
            return SelfId.make(v, kind: k, now: i64(o, "t") ?? 0)
        }
        var ai: [String: Int64] = [:]
        for o in objs("aiRecords") { if let h = str(o, "h") { ai[h] = i64(o, "t") ?? 0 } }
        let recons = objs("reconciliations").compactMap { o -> Reconciliation? in
            guard let a = str(o, "a"), let d = i64(o, "d") else { return nil }
            return Reconciliation(accountKey: a, throughDay: d, closingPaise: i64(o, "c"), createdAt: i64(o, "t") ?? 0)
        }
        let imports = objs("statementImports").compactMap { o -> StatementImport? in
            guard let id = i64(o, "id") else { return nil }
            // "st": the JSON array as text, or the array itself.
            let lines = (o["st"] as? [Any])?.compactMap { $0 as? String } ?? StatementImport.lines(fromSkippedText: str(o, "st"))
            return StatementImport(id: id, accountKey: str(o, "a"), fileName: str(o, "f") ?? "", fromDay: i64(o, "fd"), toDay: i64(o, "td"),
                                   openingPaise: i64(o, "o"), closingPaise: i64(o, "c"), rows: Int(i64(o, "r") ?? 0), skipped: Int(i64(o, "s") ?? 0),
                                   skippedLines: lines, importedAt: i64(o, "t") ?? 0)
        }
        let pairs = objs("merchantAliases").compactMap { o -> MerchantPair? in
            guard let a = str(o, "a"), let b = str(o, "b") else { return nil }
            // "s" absent: a confirmed pair.
            return MerchantPair(a: a, b: b, createdAt: i64(o, "t") ?? 0, same: o["s"] == nil || bool(o, "s"),
                                amountPaise: i64(o, "p") ?? 0, day: i64(o, "d") ?? 0)
        }
        let reasons = objs("mergeReasons").compactMap { o -> MergeReason? in
            guard let h = str(o, "h"), let code = str(o, "c").flatMap(Matcher.MergeCode.init(rawValue:)) else { return nil }
            return MergeReason(recordHash: h, withHash: str(o, "w"), code: code, createdAt: i64(o, "t") ?? 0)
        }
        return Repository.Snapshot(txns: txns, records: recs, overrides: overrides, budgets: budgets, cardEvents: cards,
                                   dismissals: dismissals, deletedHashes: deleted, accounts: accounts, selfIds: selfIds,
                                   reconciliations: recons, statementImports: imports, aiRecords: ai, merchantPairs: pairs,
                                   mergeReasons: reasons)
    }

    @MainActor
    static func export(_ repo: Repository, passphrase: String) throws -> Data {
        try encrypt(try json(repo.snapshot), passphrase: passphrase)
    }

    @MainActor
    static func restore(_ file: Data, passphrase: String, into repo: Repository) throws {
        let plain = try decrypt(file, passphrase: passphrase)
        try repo.replaceAll(with: try snapshot(fromJSON: plain))
    }
}
