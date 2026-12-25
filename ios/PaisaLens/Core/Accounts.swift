import Foundation

// Your accounts (docs/specs/my-accounts.md). Which accounts, cards and UPI IDs are the user's,
// what each one is and what to call it. Pure: the repository feeds stored rows, self IDs and
// what it has seen; the matcher, the categorisation rules and the summaries consult the book.

/// Raw values are the storage / backup values on both platforms.
enum AccountType: String, Codable, CaseIterable, Identifiable {
    case SAVINGS, CURRENT, CREDIT_CARD, DEBIT_CARD, WALLET, MEAL_CARD, LOAN, OTHER
    var id: String { rawValue }

    var label: String {
        switch self {
        case .SAVINGS: "Savings"
        case .CURRENT: "Current"
        case .CREDIT_CARD: "Credit card"
        case .DEBIT_CARD: "Debit card"
        case .WALLET: "Wallet"
        case .MEAL_CARD: "Meal card"
        case .LOAN: "Loan"
        case .OTHER: "Other"
        }
    }

    var icon: String {
        switch self {
        case .SAVINGS, .CURRENT, .OTHER: "building.columns"
        case .CREDIT_CARD, .DEBIT_CARD: "creditcard"
        case .WALLET: "wallet.pass"
        case .MEAL_CARD: "fork.knife"
        case .LOAN: "banknote"
        }
    }

    /// Money you hold: what Balances lists and own-account transfers move between.
    var holdsMoney: Bool { [.SAVINGS, .CURRENT, .WALLET, .MEAL_CARD, .OTHER].contains(self) }
}

/// Groups on the My accounts screen, in order.
enum AccountGroup: String, CaseIterable, Identifiable {
    case bank = "Bank accounts", credit = "Credit cards", debit = "Debit cards", wallets = "Wallets & meal cards", notMine = "Not mine"
    var id: String { rawValue }
}

/// A row of the `accounts` table: only accounts the user edited or added.
struct AccountRow: Codable, Equatable, Identifiable {
    var key: String
    var last4: String
    var bank: String? = nil
    /// Nil: keep the auto-guessed type.
    var type: AccountType? = nil
    var nickname: String? = nil
    var mine: Bool = true
    /// Key of the account a debit card draws from.
    var linkedTo: String? = nil
    var manual: Bool = false
    var createdAt: Int64
    var id: String { key }

    static let NICKNAME_MAX = 30
}

enum SelfIdKind: String, Codable, CaseIterable { case NAME, VPA }

/// One of the user's own names as banks print them, or one of their UPI IDs. Table `self_ids`.
struct SelfId: Codable, Equatable, Identifiable, Hashable {
    var value: String
    var kind: SelfIdKind
    var createdAt: Int64
    var id: String { value }

    /// Trimmed; names upper-cased, VPAs lower-cased. Kind from the text when not given.
    static func make(_ raw: String, kind: SelfIdKind? = nil, now: Int64 = Clock.nowMs()) -> SelfId? {
        let v = raw.collapseSpaces()
        if v.isEmpty { return nil }
        let k = kind ?? (v.contains("@") ? .VPA : .NAME)
        return SelfId(value: k == .VPA ? v.lowercased() : v.uppercased(), kind: k, createdAt: now)
    }
}

enum AccountKeys {
    /// Same key family as the HIDE_ACCOUNT dismissals.
    static func key(_ last4: String) -> String { DismissalKeys.account(last4) }
    static func last4(_ key: String) -> String { DismissalKeys.last4(key) ?? key }
    static func validLast4(_ s: String) -> Bool { (3...6).contains(s.count) && s.allSatisfy(\.isNumber) }
}

/// What the app has seen of one last4, kept up to date record by record (no rescans on ingest).
struct AccountStats: Equatable {
    var records = 0
    var banks: [String: Int] = [:]
    /// "debit card" / "card used" messages.
    var debitCard = 0
    var cardChannel = 0
    var meal = 0

    private static let DEBIT_CARD = Rx(#"\bdebit\s*card\b|\bcard\s+used\b"#, ignoreCase: true)
    private static let MEAL = Rx(#"\bmeal\b|\bpluxee\b|\bsodexo\b"#, ignoreCase: true)

    /// Adds (`sign` 1) or removes (`sign` -1) one record.
    mutating func observe(_ r: ParsedRecord, sign: Int = 1) {
        records += sign
        let bank = Banks.displayName(sender: r.sender, body: r.raw)
        if bank != "Account" {
            let n = (banks[bank] ?? 0) + sign
            banks[bank] = n > 0 ? n : nil
        }
        if r.channel == .CARD { cardChannel += sign }
        if Self.DEBIT_CARD.contains(r.raw) { debitCard += sign }
        if Banks.isMealCard(bank) || Self.MEAL.contains(r.raw) { meal += sign }
    }

    /// Most frequent bank; ties go to the alphabetically first so the result is stable.
    var bank: String? { banks.max { a, b in a.value != b.value ? a.value < b.value : a.key > b.key }?.key }
}

/// One account as the app shows and counts it: auto-detected facts with the user's edits on top.
struct Account: Identifiable, Equatable {
    let key: String
    let last4: String
    var bank: String
    var type: AccountType
    /// The user picked the type (an auto guess never takes an account out of Balances).
    var typeSetByUser = false
    var nickname: String? = nil
    var mine = true
    var linkedTo: String? = nil
    var manual = false
    var stored = false
    /// Seen in messages, statements or card alerts (false for a manual account not used yet).
    var detected = false
    var lastSeen: Int64? = nil
    var txnCount = 0
    var id: String { key }

    /// "HDFC ••1234".
    var shortName: String { "\(bank) ••\(last4)" }
    /// Tight rows: the nickname when set.
    var displayName: String { nickname ?? shortName }
    /// Detail screens: "Salary account (HDFC ••1234)".
    var fullName: String { nickname.map { "\($0) (\(shortName))" } ?? shortName }

    var group: AccountGroup {
        if !mine { return .notMine }
        switch type {
        case .CREDIT_CARD: return .credit
        case .DEBIT_CARD: return .debit
        case .WALLET, .MEAL_CARD: return .wallets
        default: return .bank
        }
    }
}

struct AccountBook: Equatable {
    static let empty = AccountBook()

    /// By key ("acct:<last4>").
    private(set) var accounts: [String: Account] = [:]
    private var bySuffix: [String: String] = [:]
    private(set) var selfIds: [SelfId] = []
    private var selfNameKeys: [String] = []
    private var selfVPAs: Set<String> = []

    init() {}

    /// `stats`: what records say per last4. `cards`: credit-card last4 → issuer (card events).
    init(stats: [String: AccountStats], cards: [String: String], rows: [AccountRow], selfIds: [SelfId]) {
        var out: [String: Account] = [:]
        for (l4, s) in stats where s.records > 0 {
            let type = Self.guess(s, creditCard: cards[l4] != nil)
            out[AccountKeys.key(l4)] = Account(key: AccountKeys.key(l4), last4: l4, bank: cards[l4] ?? s.bank ?? "Account", type: type, detected: true)
        }
        for (l4, issuer) in cards where out[AccountKeys.key(l4)] == nil {
            out[AccountKeys.key(l4)] = Account(key: AccountKeys.key(l4), last4: l4, bank: issuer, type: .CREDIT_CARD, detected: true)
        }
        for r in rows {
            var a = out[r.key] ?? Account(key: r.key, last4: r.last4, bank: r.bank ?? "Account", type: r.type ?? .SAVINGS)
            if let b = r.bank, !b.isEmpty { a.bank = b }
            if let t = r.type { a.type = t; a.typeSetByUser = true }
            a.nickname = r.nickname.flatMap { $0.trimmed.isEmpty ? nil : String($0.trimmed.prefix(AccountRow.NICKNAME_MAX)) }
            a.mine = r.mine
            a.linkedTo = (r.linkedTo == r.key) ? nil : r.linkedTo
            a.manual = r.manual
            a.stored = true
            out[r.key] = a
        }
        // A link to an account that doesn't exist is ignored.
        for (k, a) in out where a.linkedTo.map({ out[$0] == nil }) ?? false { out[k]?.linkedTo = nil }
        accounts = out
        for a in out.values.sorted(by: { $0.key < $1.key }) where a.last4.count >= 4 {
            let s = String(a.last4.suffix(4))
            if bySuffix[s] == nil || a.last4.count == 4 { bySuffix[s] = a.key }
        }
        self.selfIds = selfIds.sorted { $0.value < $1.value }
        selfNameKeys = selfIds.filter { $0.kind == .NAME }.map { Similarity.key($0.value) }.filter { !$0.isEmpty }
        selfVPAs = Set(selfIds.filter { $0.kind == .VPA }.map(\.value))
    }

    var isEmpty: Bool { accounts.isEmpty && selfIds.isEmpty }

    /// Type guess: card events → Credit card; Pluxee / Sodexo / meal → Meal card; "debit card" /
    /// "card used" → Debit card; seen only on card alerts → Other (some card, not savings); else Savings.
    static func guess(_ s: AccountStats, creditCard: Bool) -> AccountType {
        if creditCard { return .CREDIT_CARD }
        if s.meal > 0 { return .MEAL_CARD }
        if s.debitCard > 0 { return .DEBIT_CARD }
        if s.records > 0 && s.cardChannel == s.records { return .OTHER }
        return .SAVINGS
    }

    /// The account a transaction's last4 belongs to: exact, else the same last four digits
    /// (SMS keep 4 digits, manual accounts may have up to 6).
    func account(_ last4: String?) -> Account? {
        guard let l = last4, !l.isEmpty else { return nil }
        if let a = accounts[AccountKeys.key(l)] { return a }
        if l.count >= 4, let k = bySuffix[String(l.suffix(4))] { return accounts[k] }
        if l.count == 3 { return accounts.values.filter { $0.last4.hasSuffix(l) }.min { $0.key < $1.key } }
        return nil
    }

    /// The account money actually sits in: a linked debit card's parent (cycle-safe).
    func root(_ last4: String?) -> Account? {
        guard var a = account(last4) else { return nil }
        var seen: Set<String> = [a.key]
        while let p = a.linkedTo, let parent = accounts[p], !seen.contains(p) { seen.insert(p); a = parent }
        return a
    }

    /// Root last4 (or the last4 itself when the book doesn't know it).
    func rootLast4(_ last4: String) -> String { root(last4)?.last4 ?? last4 }

    /// Same account, linked cards included (matcher `sameAccount`).
    func same(_ a: String, _ b: String) -> Bool {
        if Self.suffixEqual(a, b) { return true }
        let ra = rootLast4(a), rb = rootLast4(b)
        return Self.suffixEqual(ra, rb)
    }

    static func suffixEqual(_ a: String, _ b: String) -> Bool {
        let n = min(a.count, b.count, 4)
        return n >= 3 && a.suffix(n) == b.suffix(n)
    }

    /// Marked "Not mine" (itself or the account it is linked to).
    func isNotMine(_ last4: String?) -> Bool {
        guard let a = account(last4) else { return false }
        return !a.mine || !(root(last4)?.mine ?? true)
    }

    /// The user's by default: any known last4 that isn't marked "Not mine". No last4 = unknown.
    func isMine(_ last4: String?) -> Bool {
        guard let l = last4, !l.isEmpty else { return false }
        return !isNotMine(l)
    }

    /// Type of the account money moves in (a linked debit card counts as its bank account).
    func rootType(_ last4: String?) -> AccountType? { root(last4)?.type }

    /// The last4s that roll up into `last4`'s account: the root and every card linked to it.
    func members(of last4: String) -> Set<String> {
        guard let r = root(last4) else { return [last4] }
        var out: Set<String> = [r.last4]
        for a in accounts.values where root(a.last4)?.key == r.key { out.insert(a.last4) }
        return out
    }

    /// Counterparty is one of the user's names (Similarity ≥ 0.8) or UPI IDs (exact).
    func isSelf(_ counterparty: String?) -> Bool {
        guard let cp = counterparty?.trimmed, !cp.isEmpty, !selfIds.isEmpty else { return false }
        if selfVPAs.contains(cp.lowercased()) { return true }
        // A UPI ID only matches one of your UPI IDs: "shubham@ybl" may be someone else.
        if cp.contains("@") { return false }
        let k = Similarity.key(cp)
        if k.isEmpty { return false }
        return selfNameKeys.contains { Self.similarKeys($0, k) >= 0.8 }
    }

    /// `Similarity.merchant` on precomputed keys.
    static func similarKeys(_ ka: String, _ kb: String) -> Double {
        if ka.isEmpty || kb.isEmpty { return 0 }
        if ka == kb { return 1 }
        if (ka.count >= 4 && kb.contains(ka)) || (kb.count >= 4 && ka.contains(kb)) { return 0.9 }
        func grams(_ s: String) -> [String] {
            let c = Array(s)
            return c.count < 2 ? [] : (0..<(c.count - 1)).map { String(c[$0...$0 + 1]) }
        }
        let ga = grams(ka)
        var gb = grams(kb)
        if ga.isEmpty || gb.isEmpty { return 0 }
        let n = gb.count
        var hits = 0
        for g in ga { if let i = gb.firstIndex(of: g) { hits += 1; gb.remove(at: i) } }
        return 2.0 * Double(hits) / Double(ga.count + n)
    }

    /// Credit cards the user owns.
    var mineCreditCards: [Account] { accounts.values.filter { $0.mine && $0.type == .CREDIT_CARD }.sorted { $0.key < $1.key } }

    /// Name for a transaction's account, by its root: tight rows.
    func displayName(_ last4: String?) -> String? { root(last4)?.displayName }
    /// "Salary account (HDFC ••1234)", for detail screens.
    func fullName(_ last4: String?) -> String? { account(last4)?.fullName }
    /// Nickname of a card / account, if the user gave one.
    func nickname(_ last4: String?) -> String? { account(last4)?.nickname }
}

// MARK: Rules (spec section 5)

enum AccountRules {
    /// "TRANSFER TO XXXX9876", "A/c *1234", "4160XXXXXX5678": masked numbers only, never bare digits.
    private static let MASKED = Rx(#"(?:[x*•]{2,}|(?<![\w*])\*)\s?(\d{3,6})\b"#, ignoreCase: true)
    private static let OFFSET_KINDS: Set<Kind> = [.REFUND, .REVERSAL, .CASHBACK, .FAILED]
    /// "debited from A/c XX1234": the bank account a message says the money left.
    private static let BANK_AC = Rx(#"\b(?:a/c|acct|account)\.?\s*(?:no\.?)?\s*[:\-]?\s*[x*.]*\s*(\d{3,6})\b"#, ignoreCase: true)
    /// A payee / narration that is a credit-card bill: CRED, "credit card", card-only issuers.
    private static let CARD_BILL_WORDS = Rx(#"\bcred\b|credit\s*card|\bcc\s*(?:bill|payment|pay|dues)?\b|ccpay|card\s*(?:bill|payment|dues)|\bonecard\b|\bamex\b|american\s+express|\bsbi\s*card\b"#, ignoreCase: true)

    /// "… To SBI CARD", "towards your credit card", "paid to CRED": a raw message naming a card bill
    /// as where the money went (the parser marks these as card payments and keeps no payee).
    private static let TO_CARD_BILL = Rx(#"\b(?:to|towards)\s+(?:your\s+)?(?:[a-z]+\s+){0,3}?(?:credit\s*card|sbi\s*card|cred\b|onecard|amex|american\s+express|cc\s+bill)"#, ignoreCase: true)

    /// Text that names a credit-card bill as the payee. Raw bank SMS are left out (every HDFC
    /// message says "HDFC"); statement narrations and counterparties are checked.
    static func looksLikeCardBill(_ t: TxnEntity, records: [ParsedRecord], book: AccountBook) -> Bool {
        let cards = book.mineCreditCards
        if cards.isEmpty { return false }
        let texts = records.compactMap(\.counterparty) + [t.counterparty].compactMap { $0 } + records.filter { $0.source == .STATEMENT }.map(\.raw)
        for x in texts {
            if CARD_BILL_WORDS.contains(x) { return true }
            let l = x.lowercased()
            if l.contains("card") && cards.contains(where: { l.contains(Cards.issuerKeyword($0.bank).lowercased()) }) { return true }
        }
        return false
    }

    /// One of your bank accounts named with "A/c" in the text, other than `own`.
    static func namedBankAccount(_ texts: [String], own: String?, book: AccountBook) -> Account? {
        for t in texts {
            for m in BANK_AC.findAll(t) {
                let d = m.g(1)
                guard let r = book.root(d), book.isMine(d), r.type.holdsMoney, r.type != .MEAL_CARD else { continue }
                if let o = own, book.same(o, d) { continue }
                return r
            }
        }
        return nil
    }
    /// Kinds that can be one side of a transfer between your accounts.
    static let PAIR_KINDS: Set<Kind> = [.PAYMENT, .BILL_PAYMENT, .WALLET_TOPUP]

    /// Words that, just before a masked number, say money moved to or from it. "by" and "from" come
    /// before the account that paid, so the nearest of these words decides.
    private static let CONTEXT_WORDS = Rx(#"\b(to|trf|tfr|transfer(?:red)?|self|imps|neft|rtgs|by|from)\b"#, ignoreCase: true)
    private static let CONTEXT_CHARS = 25
    private static let CELL_SEPARATORS: Set<Character> = [",", ";", "\t", "|"]

    /// Where the masked number at `range` sits in a raw message or statement row. A number filling
    /// a whole CSV cell is the row's own account, and one after "by" / "from" is who paid: neither
    /// names another account. `needsWord`: a transfer word must come before it.
    private static func namesDestination(_ text: String, _ range: NSRange, statement: Bool, needsWord: Bool) -> Bool {
        let s = text as NSString
        let before = s.substring(to: range.location), after = s.substring(from: range.location + range.length)
        let pad = CharacterSet(charactersIn: " \"")
        let left = before.trimmingCharacters(in: pad).last, right = after.trimmingCharacters(in: pad).first
        if left.map(CELL_SEPARATORS.contains) ?? true && right.map(CELL_SEPARATORS.contains) ?? true { return false }
        var window = before.suffix(CONTEXT_CHARS)
        // A word in the previous cell of a statement row says nothing about this one.
        if statement, let cut = window.lastIndex(where: CELL_SEPARATORS.contains) { window = window[window.index(after: cut)...] }
        guard let word = CONTEXT_WORDS.findAll(String(window)).last?.g(1).lowercased() else { return !needsWord }
        return word != "by" && word != "from"
    }

    /// Another of your accounts named by the records, other than the transaction's own (by root):
    /// any masked number in a payee / payer name, or one in transfer context in the raw text. A
    /// loan or credit card is named by "for / towards …" too, unless a statement row has no account.
    /// Debit cards and unknown-type cards are never a destination: "POS 4160XXXX5678" is the card used.
    static func namedAccount(_ records: [(raw: String, statement: Bool)], counterparties: [String], own: String?, book: AccountBook) -> Account? {
        if book.accounts.isEmpty { return nil }
        let ownRoot = own.flatMap { book.root($0)?.key }
        func other(_ digits: String) -> Account? {
            guard let r = book.root(digits), book.isMine(digits), r.key != ownRoot else { return nil }
            if r.type == .DEBIT_CARD || (r.type == .OTHER && !r.typeSetByUser) { return nil }
            if let o = own, book.same(o, digits) { return nil }
            return r
        }
        for x in records {
            for m in MASKED.findAll(x.raw) {
                guard let r = other(m.g(1)) else { continue }
                let lender = r.type == .LOAN || r.type == .CREDIT_CARD
                if namesDestination(x.raw, m.range, statement: x.statement, needsWord: !lender || (own == nil && x.statement)) { return r }
            }
        }
        for t in counterparties {
            for m in MASKED.findAll(t) { if let r = other(m.g(1)) { return r } }
        }
        return nil
    }

    /// What the account rules decided, and why.
    struct Decision: Equatable {
        enum Why: Equatable {
            /// The categorizer's answer stood.
            case categorizer(Categorizer.Why)
            /// Linked to the payment it refunds / reverses.
            case offset
            /// A linked transfer, another of your accounts named in it, or one of your names / UPI IDs.
            case linked, namedAccount, selfId
            /// The other account's (or its own account's) type decides: card, loan, wallet.
            case accountType, cardBillWords, mealCard
        }
        let category: Category
        let why: Why
        /// The other account of yours involved, when the rules know it.
        var target: Account? = nil
    }

    static func category(_ t: TxnEntity, records: [ParsedRecord], peer: TxnEntity?, book: AccountBook,
                         overrides: [String: Category]) -> Category {
        decide(t, records: records, peer: peer, book: book, overrides: overrides).category
    }

    /// Category of an unlocked transaction: the categorizer, then what your accounts say.
    /// Precedence: card bill > loan EMI > wallet / meal card > own transfer / self ID > categorizer.
    /// `peer`: the other side of its transfer link, if any.
    static func decide(_ t: TxnEntity, records: [ParsedRecord], peer: TxnEntity?, book: AccountBook,
                       overrides: [String: Category]) -> Decision {
        let (base, baseWhy) = Categorizer.explain(t.counterparty, t.direction, t.kind, isTransfer: false, overrides: overrides)
        let plain = Decision(category: base, why: .categorizer(baseWhy))
        if t.offsetOfId != nil { return Decision(category: .REFUND, why: .offset) }
        if OFFSET_KINDS.contains(t.kind) { return plain }
        let linked = t.transferPeerId != nil
        if book.isEmpty { return linked ? Decision(category: .TRANSFER, why: .linked) : plain }

        let ownMine = book.isMine(t.accountLast4) || t.accountLast4 == nil
        let ownType = book.rootType(t.accountLast4)
        // The other side: the linked transaction's account, else an account named in the text.
        var target: Account? = nil
        var peerIsSomeoneElse = false
        if let p = peer {
            if book.isNotMine(p.accountLast4) || !ownMine { peerIsSomeoneElse = true }
            else { target = book.root(p.accountLast4) }
        } else if ownMine && PAIR_KINDS.contains(t.kind) {
            target = namedAccount(records.map { ($0.raw, $0.source == .STATEMENT) }, counterparties: records.compactMap(\.counterparty),
                                  own: t.accountLast4, book: book)
        }
        let isSelf = PAIR_KINDS.contains(t.kind) && ownMine &&
            (records.contains { book.isSelf($0.counterparty) } || book.isSelf(t.counterparty))
        if peerIsSomeoneElse { return plain }
        // Why `target` is known.
        let via: Decision.Why = peer != nil ? .linked : .namedAccount
        func said(_ c: Category, _ why: Decision.Why, _ other: Account? = nil) -> Decision { Decision(category: c, why: why, target: other) }

        switch t.direction {
        case .DEBIT:
            let ownHoldsMoney = ownType.map { $0.holdsMoney || $0 == .DEBIT_CARD } ?? true
            // Banks often say "card" when paying a card bill; a named credit card of yours from
            // your bank account is a bill payment even then. A debit-card purchase is not.
            let paysNamedCard = target?.type == .CREDIT_CARD && ownType != .CREDIT_CARD && ownType != .DEBIT_CARD && ownHoldsMoney
            let fromCard = ownType == .CREDIT_CARD || (t.channel == .CARD && peer == nil && !paysNamedCard)
            // "Rs.5000 debited from A/c XX1234 towards Credit Card XX4002": parsers read the card's
            // digits, but the money left your bank account.
            if ownType == .CREDIT_CARD && peer == nil && PAIR_KINDS.contains(t.kind) &&
                namedBankAccount(records.map(\.raw), own: t.accountLast4, book: book) != nil { return said(.CARD_BILL, .namedAccount, book.root(t.accountLast4)) }
            if let tt = target?.type, !fromCard {
                switch tt {
                case .CREDIT_CARD: return said(.CARD_BILL, via, target)
                case .LOAN: return said(.EMI, via, target)
                case .WALLET, .MEAL_CARD: return said(.WALLET, via, target)
                default: return said(.TRANSFER, via, target)
                }
            }
            if linked { return said(.TRANSFER, .linked, target) }
            if ownType != .CREDIT_CARD && peer == nil && ownMine && ownHoldsMoney && t.kind == .PAYMENT && !book.mineCreditCards.isEmpty &&
                ((t.channel != .CARD && looksLikeCardBill(t, records: records, book: book)) ||
                 records.contains { $0.source != .STATEMENT && TO_CARD_BILL.contains($0.raw) }) { return said(.CARD_BILL, .cardBillWords) }
            if isSelf && !fromCard { return said(.TRANSFER, .selfId) }
            if ownType == .MEAL_CARD && base == .OTHER { return said(.FOOD, .mealCard) }
            return plain
        case .CREDIT:
            switch ownType {
            case .CREDIT_CARD?:
                // The card's own "payment received" is not income. A guessed card type (a bank
                // account may share the last four digits) only converts card-like credits.
                let sure = book.root(t.accountLast4)?.typeSetByUser == true || t.channel == .CARD || t.kind == .BILL_PAYMENT
                if (base == .INCOME && sure) || linked || target != nil { return said(.CARD_BILL, target != nil ? via : .accountType, target) }
            case .LOAN?:
                if base == .INCOME || linked || target != nil { return said(.EMI, .accountType, target) }
            case .MEAL_CARD?:
                // Employer loads are a benefit, not income.
                if base == .INCOME { return said(linked || target != nil ? .TRANSFER : .WALLET, .accountType, target) }
            default: break
            }
            if linked || target != nil { return said(.TRANSFER, linked ? .linked : .namedAccount, target) }
            if isSelf { return said(.TRANSFER, .selfId) }
            return plain
        }
    }

    // MARK: third-party evidence (spec section 5a)

    /// What one side of a possible own-account transfer says about where the money went.
    enum TransferEvidence: Equatable { case ownAccount, thirdParty, none }

    /// Words that name nobody. IN / OUT / CR / DR are what statement narrations leave behind
    /// ("IMPS OUT 4365…"); BANK / LTD / LIMITED are what's left around a bank's name.
    static let GENERIC_WORDS: Set<String> = ["UPI", "IMPS", "NEFT", "RTGS", "TRANSFER", "TRF", "FT", "TO", "FROM", "BY", "SELF", "OWN",
                                             "ACCOUNT", "IN", "OUT", "CR", "DR", "BANK", "LTD", "LIMITED"]
    private static let AC_WORD = Rx(#"\ba/c\b"#, ignoreCase: true)
    private static let SELF_TRANSFER = Rx(#"^\s*self[\s-]*transfer"#, ignoreCase: true)

    /// A real name or merchant: something is left once generic words, bank names, numbers and masks go.
    static func isRealName(_ counterparty: String) -> Bool {
        if counterparty.contains("@") { return true }
        let rest = Banks.removingNames(AC_WORD.replace(counterparty, with: " "))
        return rest.uppercased().split(whereSeparator: { !$0.isLetter && !$0.isNumber }).contains { w in
            !GENERIC_WORDS.contains(String(w)) && !w.contains(where: \.isNumber) && !w.allSatisfy { $0 == "X" }
        }
    }

    /// `side`'s evidence in a pair whose other account is `other`. Own evidence wins over a name.
    static func transferEvidence(_ side: Side, other: String?, book: AccountBook) -> TransferEvidence {
        let names = side.counterparties
        if names.contains(where: { SELF_TRANSFER.contains($0) || book.isSelf($0) }) { return .ownAccount }
        if let o = other.flatMap({ book.root($0)?.key }),
           namedAccount(side.texts.map { ($0, side.statement) }, counterparties: names, own: side.accountLast4, book: book)?.key == o {
            return .ownAccount
        }
        let thirdParty = names.contains { n in
            isRealName(n) && !MASKED.findAll(n).contains { book.account($0.g(1)) != nil && book.isMine($0.g(1)) }
        }
        return thirdParty ? .thirdParty : .none
    }

    /// Whether two sides may be linked (or suggested) as a transfer between your accounts: a side
    /// naming someone else blocks it unless either side shows the money stayed yours. Paying a
    /// credit card or loan (and topping up a wallet) names the lender or wallet, so those pass.
    static func allowsTransfer(debit d: Side, credit c: Side, book: AccountBook) -> Bool {
        switch book.rootType(c.accountLast4) {
        case .CREDIT_CARD?, .LOAN?: return true
        case .WALLET?, .MEAL_CARD?:
            if d.kind == .WALLET_TOPUP || (d.counterparties + d.texts).contains(where: { TOP_UP_WORDS.contains($0) }) { return true }
        default: break
        }
        let a = transferEvidence(d, other: c.accountLast4, book: book), b = transferEvidence(c, other: d.accountLast4, book: book)
        return a == .ownAccount || b == .ownAccount || (a != .thirdParty && b != .thirdParty)
    }

    private static let TOP_UP_WORDS = Rx(#"add(?:ed)?\s*money|wallet|top[\s-]?up"#, ignoreCase: true)

    // MARK: transfer pairs

    /// One side of a possible transfer, as the pairing rule needs it.
    struct Side {
        let id: Int64
        let amountPaise: Int64
        let direction: Direction
        let kind: Kind
        let channel: Channel
        let accountLast4: String?
        let timestamp: Int64
        let timeKnown: Bool
        let statement: Bool
        /// Every name the records (and the transaction) give, and the raw messages / rows.
        let counterparties: [String]
        let texts: [String]
        var linked = false
        var locked = false
        var excludedOffset = false

        init(_ t: TxnEntity, records: [ParsedRecord]) {
            let statement = records.contains { $0.source == .STATEMENT }
            counterparties = records.compactMap(\.counterparty) + [t.counterparty].compactMap { $0 }
            texts = records.map(\.raw)
            id = t.id; amountPaise = t.amountPaise; direction = t.direction; kind = t.kind; channel = t.channel
            accountLast4 = t.accountLast4; timestamp = t.timestamp; timeKnown = t.timeKnown; self.statement = statement
            linked = t.transferPeerId != nil; locked = t.categoryLocked; excludedOffset = t.offsetOfId != nil
        }

        init(id: Int64, _ c: Matcher.Candidate) {
            self.id = id; amountPaise = c.amountPaise; direction = c.direction; kind = c.kind
            channel = c.records.map(\.channel).first { $0 != .OTHER } ?? .OTHER
            accountLast4 = c.records.compactMap(\.accountLast4).first
            timestamp = c.timestamp; timeKnown = c.records.contains(where: \.timeKnown); statement = c.sources.contains(.STATEMENT)
            linked = c.linked
            counterparties = c.records.compactMap(\.counterparty); texts = c.records.map(\.raw)
        }

        init(_ r: ParsedRecord) {
            counterparties = [r.counterparty].compactMap { $0 }; texts = [r.raw]
            id = 0; amountPaise = r.amountPaise; direction = r.direction; kind = r.kind; channel = r.channel
            accountLast4 = r.accountLast4; timestamp = r.timestamp; timeKnown = r.timeKnown; statement = r.source == .STATEMENT
        }
    }

    static let CARD_PAYMENT_WINDOW_MS: Int64 = 3 * 86_400_000

    /// A debit on one of your accounts and a credit of the same amount on another of them, close
    /// enough in time to be the same money: live messages within the live window, statement rows
    /// the same or next day, a credit card's payment credit within 3 days.
    static func canPair(debit d: Side, credit c: Side, book: AccountBook, zone: TimeZone) -> Bool {
        guard d.direction == .DEBIT, c.direction == .CREDIT, d.amountPaise == c.amountPaise else { return false }
        guard !d.linked, !c.linked, !d.locked, !c.locked, !d.excludedOffset, !c.excludedOffset else { return false }
        guard PAIR_KINDS.contains(d.kind), [.PAYMENT, .BILL_PAYMENT].contains(c.kind) else { return false }
        guard let da = d.accountLast4, let ca = c.accountLast4, book.isMine(da), book.isMine(ca), !book.same(da, ca) else { return false }
        // A card purchase isn't a transfer, and a credit card pays nothing into your other accounts.
        guard d.channel != .CARD, let dt = book.rootType(da), dt != .CREDIT_CARD, dt != .LOAN else { return false }
        guard let ct = book.rootType(ca), ct != .MEAL_CARD, ct != .DEBIT_CARD, !(ct == .OTHER && !(book.root(ca)?.typeSetByUser ?? false)) else { return false }
        if ct == .CREDIT_CARD { return abs(d.timestamp - c.timestamp) <= CARD_PAYMENT_WINDOW_MS }
        let inTime = d.statement || c.statement || !d.timeKnown || !c.timeKnown
            ? abs(Matcher.dayOf(d.timestamp, zone) - Matcher.dayOf(c.timestamp, zone)) <= 1
            : abs(d.timestamp - c.timestamp) <= Matcher.LIVE_WINDOW_MS
        // Last: it reads the text.
        return inTime && allowsTransfer(debit: d, credit: c, book: book)
    }

    /// Pairs to link among `scope` (and their same-amount neighbours). A side with two possible
    /// partners is left alone: ambiguous pairs are never linked automatically. `blocked`: pairs
    /// the user said were not a transfer.
    static func pairs(scope: [Int64], sides: (Int64) -> Side?, neighbours: (Int64) -> [Int64],
                      blocked: Set<PairKey>, book: AccountBook, zone: TimeZone) -> [(debit: Int64, credit: Int64)] {
        var out: [(Int64, Int64)] = []
        var used = Set<Int64>()
        func partners(_ s: Side) -> [Side] {
            neighbours(s.id).compactMap(sides).filter { o in
                o.id != s.id && !blocked.contains(PairKey(s.id, o.id)) &&
                    (s.direction == .DEBIT ? canPair(debit: s, credit: o, book: book, zone: zone) : canPair(debit: o, credit: s, book: book, zone: zone))
            }
        }
        for id in scope.sorted() where !used.contains(id) {
            guard let s = sides(id) else { continue }
            let ps = partners(s).filter { !used.contains($0.id) }
            guard ps.count == 1, let o = ps.first else { continue }
            let back = partners(o).filter { !used.contains($0.id) }
            guard back.count == 1, back[0].id == s.id else { continue }
            let (d, c) = s.direction == .DEBIT ? (s.id, o.id) : (o.id, s.id)
            out.append((d, c)); used.insert(d); used.insert(c)
        }
        return out
    }

    /// Unordered pair of transaction ids.
    struct PairKey: Hashable {
        let a: Int64, b: Int64
        init(_ x: Int64, _ y: Int64) { a = min(x, y); b = max(x, y) }
    }

    // MARK: self ID suggestions

    /// Names / VPAs that show up on both sides of transfers between two of your accounts within
    /// 10 minutes (the payee of the debit and the payer of the credit). Not saved until confirmed.
    static func suggestSelfIds(txns: [TxnEntity], records: (Int64) -> [ParsedRecord], book: AccountBook) -> [SelfId] {
        var out: [String: SelfId] = [:]
        let have = Set(book.selfIds.map(\.value))
        let byAmount = Dictionary(grouping: txns.filter { book.isMine($0.accountLast4) }) { $0.amountPaise }
        for (_, list) in byAmount where list.count > 1 {
            for d in list where d.direction == .DEBIT {
                for c in list where c.direction == .CREDIT && abs(c.timestamp - d.timestamp) <= Matcher.LIVE_WINDOW_MS {
                    guard let da = d.accountLast4, let ca = c.accountLast4, !book.same(da, ca), book.isMine(da), book.isMine(ca) else { continue }
                    let dn = records(d.id).compactMap(\.counterparty) + [d.counterparty].compactMap { $0 }
                    let cn = records(c.id).compactMap(\.counterparty) + [c.counterparty].compactMap { $0 }
                    // A pair naming two different parties is two payments, not a transfer. Both naming
                    // the same one is how your own not-yet-saved name shows up.
                    guard allowsTransfer(debit: Side(d, records: records(d.id)), credit: Side(c, records: records(c.id)), book: book) ||
                            dn.contains(where: { a in cn.contains { Similarity.merchant(Categorizer.displayName(a), Categorizer.displayName($0)) >= 0.8 } })
                    else { continue }
                    for n in dn + cn where n.contains("@") {
                        if let s = SelfId.make(n, kind: .VPA), !have.contains(s.value) { out[s.value] = s }
                    }
                    for a in dn where !a.contains("@") {
                        guard cn.contains(where: { !$0.contains("@") && Similarity.merchant(a, $0) >= 0.8 }) else { continue }
                        if let s = SelfId.make(a, kind: .NAME), !have.contains(s.value) { out[s.value] = s }
                    }
                }
            }
        }
        return out.values.sorted { $0.value < $1.value }
    }

    // MARK: statement import

    private static let STATEMENT_ACCOUNT = [
        Rx(#"\b(?:a/?c|acct|account)\s*(?:no\.?|number|num|#)?\s*[:\-.]?\s*[x*\d\s\-]*?[x*.…•]+\s?(\d{3,6})\b"#, ignoreCase: true),
        Rx(#"\b(?:a/?c|acct|account)\s*(?:no\.?|number|num|#)\s*[:\-.]?\s*(?:\.{2,}|…)?\s*(\d{6,20})\b"#, ignoreCase: true),
        Rx(#"[x*]{4,}\s?(\d{4})\b"#, ignoreCase: true),
    ]

    private static let COLUMN_HEADER = Rx(#"\b(?:narration|description|particulars|withdrawal|remarks|transaction details)\b"#, ignoreCase: true)

    /// Account number ending printed on a statement ("XXXXXXXX1234", "A/c No: …1234",
    /// "Account Number: 50100012341234"), last four digits.
    static func statementLast4(_ text: String) -> String? {
        // Only above the column header: a row saying "TRANSFER TO XXXX9876" isn't the account.
        var headLines: [Substring] = []
        for line in text.prefix(4000).split(separator: "\n", omittingEmptySubsequences: false) {
            if COLUMN_HEADER.contains(String(line)) { break }
            headLines.append(line)
        }
        let head = headLines.joined(separator: "\n")
        for re in STATEMENT_ACCOUNT {
            if let m = re.find(head) { return String(m.g(1).suffix(4)) }
        }
        return nil
    }

    /// Accounts offered when importing a statement: yours, not credit cards.
    static func statementChoices(_ book: AccountBook) -> [Account] {
        book.accounts.values.filter { $0.mine && $0.type != .CREDIT_CARD && $0.type != .DEBIT_CARD && $0.linkedTo == nil }
            .sorted { ($0.nickname == nil ? 1 : 0, $0.bank, $0.last4) < ($1.nickname == nil ? 1 : 0, $1.bank, $1.last4) }
    }

    /// The choice to preselect for a statement's text.
    static func preselect(_ text: String, choices: [Account]) -> Account? {
        guard let l4 = statementLast4(text) else { return nil }
        return choices.first { AccountBook.suffixEqual($0.last4, l4) }
    }
}
