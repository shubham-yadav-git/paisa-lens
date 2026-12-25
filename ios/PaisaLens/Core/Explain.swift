import Foundation

// "Why this?" on a transaction's detail (docs/specs/explain-transaction.md). Every line comes from
// the rules the app itself uses (Matcher, AccountRules, Categorizer, TxnView, Cards, Insights,
// reconciliation marks): this file only asks them and words the answer. Read-only.

struct ExplainLine: Equatable, Identifiable {
    /// Raw values are platform-neutral: shared with Android and the vectors (testdata/explain.json).
    enum Kind: String, Codable {
        case source, mergeReason = "merge_reason", counted, category, account, link, recurring, reconciled, question
    }

    enum Action: Equatable {
        /// Show the raw text of a record.
        case raw(recordId: Int64)
        case changeCategory
        case openAccount(key: String)
        case openTxn(Int64)
        case drill(TxnFilter)
        /// An open question, answered inline.
        case review(Int64)
    }

    var id: Int = 0
    let kind: Kind
    let text: String
    let icon: String
    var action: Action? = nil
}

/// Dates and names as the explanation prints them: in the repository's time zone and a fixed
/// locale, so both platforms write the same words.
struct ExplainWords {
    let zone: TimeZone
    let now: Int64

    init(zone: TimeZone, now: Int64 = Clock.nowMs()) { self.zone = zone; self.now = now }

    private func format(_ ms: Int64, _ pattern: String) -> String {
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US_POSIX")
        f.timeZone = zone
        f.dateFormat = pattern
        f.amSymbol = "am"; f.pmSymbol = "pm"
        return f.string(from: Clock.date(ms))
    }

    /// "24 Dec", with the year when it isn't this one.
    func date(_ ms: Int64) -> String {
        format(ms, YearMonth.of(ms, zone).year == YearMonth.of(now, zone).year ? "d MMM" : "d MMM yyyy")
    }
    func epochDay(_ day: Int64) -> String { date(EpochDay.ms(day, hour: 12, zone: zone)) }
    func time(_ ms: Int64) -> String { format(ms, "h:mm a") }
    /// "24 Dec, 9:15 pm", or the date alone when the time isn't known.
    func dateTime(_ ms: Int64, timeKnown: Bool) -> String { timeKnown ? "\(date(ms)), \(time(ms))" : date(ms) }

    /// "₹450 Swiggy".
    static func money(_ t: TxnEntity) -> String { "\(Amounts.format(t.amountPaise)) \(t.displayName)" }

    /// "PhonePe" for a package name, "HDFCBK" for "AD-HDFCBK".
    static func senderName(_ sender: String) -> String { NotificationParser.APPS[sender] ?? Banks.clean(sender) }

    static func gap(_ ms: Int64) -> String {
        let minutes = abs(ms) / 60_000
        if minutes < 1 { return "less than a minute" }
        if minutes < 120 { return "\(minutes) minute\(minutes == 1 ? "" : "s")" }
        return "\(minutes / 60) hours"
    }
}

enum Explain {
    @MainActor
    static func transaction(_ txnId: Int64, _ repo: Repository, now: Int64 = Clock.nowMs()) -> [ExplainLine] {
        guard let t = repo.txns[txnId] else { return [] }
        let words = ExplainWords(zone: repo.zone, now: now)
        let records = repo.records(of: txnId)
        let book = repo.book
        let peer = t.transferPeerId.flatMap { repo.txns[$0] }
        let decision = AccountRules.decide(t, records: records.map(\.p), peer: peer, book: book, overrides: repo.overrides)
        let bill = cardBill(t, decision: decision, peer: peer, repo: repo)

        var out = sources(records, repo: repo, words: words)
        out += mergeReasons(records, repo: repo, words: words)
        out.append(counted(t, peer: peer, decision: decision, bill: bill, book: book))
        out.append(category(t, decision: decision, repo: repo))
        out += account(t, book: book)
        out += links(t, peer: peer, bill: bill, repo: repo, words: words)
        out += recurring(t, repo: repo)
        out += reconciled(t, repo: repo, words: words)
        out += questions(t, repo: repo, words: words)
        for i in out.indices { out[i].id = i }
        return out
    }

    // MARK: where it came from

    @MainActor
    private static func sources(_ records: [RecordEntity], repo: Repository, words: ExplainWords) -> [ExplainLine] {
        var out = records.map { r -> ExplainLine in
            let p = r.p
            let text: String, icon: String
            switch p.source {
            case .SMS:
                icon = "message"
                if p.sender == SmsParser.PASTE_SENDER { text = "Pasted message" }
                else if p.sender == SmsParser.UNKNOWN_SENDER || p.sender.isEmpty { text = "Bank SMS" }
                else { text = "Bank SMS from \(ExplainWords.senderName(p.sender))" }
            case .NOTIFICATION:
                // Bank alert emails are stored as notifications, sender "email:<domain or name>".
                if p.sender.hasPrefix(EmailParser.SENDER_PREFIX) {
                    icon = "envelope"
                    text = "Bank email from \(p.sender.dropFirst(EmailParser.SENDER_PREFIX.count))"
                } else {
                    icon = "bell"
                    text = "\(ExplainWords.senderName(p.sender)) notification"
                }
            case .STATEMENT:
                icon = "doc.text"
                let bank = repo.book.account(p.accountLast4)?.bank
                text = (bank.map { $0 == "Account" ? "Statement" : "\($0) statement" } ?? "Statement") + " (\(p.sender))"
            case .ORDER:
                icon = "bag"
                text = "Order email from \(p.sender)"
            case .MANUAL:
                icon = "pencil"
                text = Reconcile.isAdjustment([p]) ? "Added by you (reconciliation adjustment)" : "Added by you"
            }
            return ExplainLine(kind: .source, text: "\(text) · \(words.dateTime(p.timestamp, timeKnown: p.timeKnown))",
                               icon: icon, action: .raw(recordId: r.id))
        }
        if records.contains(where: { repo.aiRecords[$0.p.rawHash] != nil }) {
            out.append(ExplainLine(kind: .source, text: "Read by on-device AI", icon: "sparkles"))
        }
        return out
    }

    // MARK: why these were combined

    static let COMBINED_EARLIER = "Combined earlier"

    /// One line per merge: the reason recorded at merge time, else the best the records still show.
    @MainActor
    private static func mergeReasons(_ records: [RecordEntity], repo: Repository, words: ExplainWords) -> [ExplainLine] {
        if records.count < 2 { return [] }
        let list = records.map(\.p)
        var texts: [String] = []
        var unexplained: [ParsedRecord] = []
        for r in list {
            guard let why = repo.mergeReasons[r.rawHash] else { unexplained.append(r); continue }
            let others = list.filter { $0.rawHash != r.rawHash }
            if let other = others.first(where: { $0.rawHash == why.withHash }) {
                texts.append(text(why.code, r, other, repo: repo, words: words))
            } else if why.code == .confirmed {
                texts.append(text(.confirmed, r, r, repo: repo, words: words))
            } else {
                // The record that showed it was separated: claim only what the others still show.
                texts.append(recomputed(r, others, repo: repo, words: words))
            }
        }
        // n records need n − 1 reasons; merges from before reasons were kept are worked out again.
        var missing = records.count - 1 - texts.count
        for r in unexplained.dropFirst() where missing > 0 {
            missing -= 1
            texts.append(recomputed(r, list.filter { $0.rawHash != r.rawHash }, repo: repo, words: words))
        }
        var seen = Set<String>()
        return texts.filter { seen.insert($0).inserted }.map { ExplainLine(kind: .mergeReason, text: $0, icon: "link") }
    }

    @MainActor
    private static func recomputed(_ r: ParsedRecord, _ others: [ParsedRecord], repo: Repository, words: ExplainWords) -> String {
        if let ref = Matcher.usableRef(r), let o = others.first(where: { $0.ref.map(Matcher.normRef) == ref }) {
            return text(.ref, r, o, repo: repo, words: words)
        }
        if let b = r.balancePaise, let a = r.accountLast4,
           let o = others.first(where: { $0.balancePaise == b && $0.accountLast4.map { repo.book.same($0, a) } == true }) {
            return text(.balance, r, o, repo: repo, words: words)
        }
        let day = { (ms: Int64) in Matcher.dayOf(ms, repo.zone) }
        var shared = ["same amount"]
        if others.contains(where: { day($0.timestamp) == day(r.timestamp) }) { shared.append("day") }
        if let a = r.accountLast4, others.contains(where: { $0.accountLast4.map { repo.book.same($0, a) } == true }) { shared.append("account") }
        return "\(COMBINED_EARLIER) (\(list(shared)))"
    }

    /// "same amount, day and account".
    private static func list(_ parts: [String]) -> String {
        parts.count < 2 ? parts.joined() : parts.dropLast().joined(separator: ", ") + " and " + parts.last!
    }

    @MainActor
    static func text(_ code: Matcher.MergeCode, _ r: ParsedRecord, _ o: ParsedRecord, repo: Repository, words: ExplainWords) -> String {
        let sameDay = Matcher.dayOf(r.timestamp, repo.zone) == Matcher.dayOf(o.timestamp, repo.zone)
        let names = [o.counterparty, r.counterparty].compactMap { $0 }.map(Categorizer.displayName)
        let pair = names.count == 2 && names[0].lowercased() != names[1].lowercased() ? names : Array(names.prefix(1))
        switch code {
        case .ref:
            // The other record's first: the proof may have come from a record that moved with `r`.
            let ref = Matcher.usableRef(o) ?? Matcher.usableRef(r) ?? ""
            let upi = RefFamily.of(ref) == .rrn && (r.channel == .UPI || o.channel == .UPI)
            return "Same \(upi ? "UPI reference" : "reference") \(ref)"
        case .balance:
            return "Same balance after payment" + ((o.balancePaise ?? r.balancePaise).map { " (\(Amounts.format($0)))" } ?? "")
        case .balanceChain:
            return "The account balance moved only once, so this is one payment"
        case .merchant:
            return "\(sameDay ? "Same day" : "Close in time"), amount and merchant" + (pair.isEmpty ? "" : " (\(pair.joined(separator: " = ")))")
        case .similar:
            return "\(sameDay ? "Same day" : "Close in time"), amount and a similar merchant name" + (pair.isEmpty ? "" : " (\(pair.joined(separator: " ≈ ")))")
        case .time:
            let account = r.accountLast4 != nil && o.accountLast4 != nil
            if r.timeKnown && o.timeKnown {
                return "Same amount\(account ? " and account" : ""), \(ExplainWords.gap(r.timestamp - o.timestamp)) apart"
            }
            return "Same \(list([sameDay ? "day" : nil, "amount", account ? "account" : nil].compactMap { $0 }))"
        case .confirmed:
            return "You confirmed same payment"
        }
    }

    // MARK: how it's counted

    /// The card a card-bill payment paid, and the statement it went to when one is on record.
    struct CardBill: Equatable {
        var card: Account?
        var statement: CardEvent?
    }

    @MainActor
    private static func cardBill(_ t: TxnEntity, decision: AccountRules.Decision, peer: TxnEntity?, repo: Repository) -> CardBill? {
        guard t.category == .CARD_BILL else { return nil }
        let book = repo.book
        let known = [decision.target, peer.flatMap { book.root($0.accountLast4) }, book.root(t.accountLast4)]
            .compactMap { $0 }.first { $0.type == .CREDIT_CARD }
        var out = CardBill(card: known)
        let ids = Set([t.id, peer?.id].compactMap { $0 })
        let txns = Array(repo.txns.values)
        let events = Dictionary(grouping: repo.allCardEvents.filter { $0.timestamp < t.timestamp }, by: \.cardLast4)
        for (last4, list) in events.sorted(by: { $0.key < $1.key }) {
            if let k = known, !book.same(k.last4, last4) { continue }
            guard let statement = Cards.billStatement(list) else { continue }
            let issuer = list.last { $0.issuer != CardAlerts.UNKNOWN_ISSUER }?.issuer ?? CardAlerts.UNKNOWN_ISSUER
            let paid = Cards.paidTxns(statement: statement, issuer: issuer, txns: txns, book: book)
            guard paid.contains(where: { ids.contains($0.id) }) else { continue }
            out.statement = statement
            out.card = out.card ?? book.account(last4)
            break
        }
        return out
    }

    @MainActor
    private static func counted(_ t: TxnEntity, peer: TxnEntity?, decision: AccountRules.Decision, bill: CardBill?, book: AccountBook) -> ExplainLine {
        let view = t.toView(book: book)
        let text: String
        switch view.counting {
        case .spending: text = "Counted as spending in \(t.category.label)"
        case .income: text = "Counted as income"
        case .refund: text = "Refund: reduces spending"
        case .failed: text = "Not counted: failed or reversed"
        case .notMine:
            let name = book.root(t.accountLast4)?.displayName
            text = "Not counted: account marked not mine" + (name.map { " (\($0))" } ?? "")
        case .excluded: text = "Not counted: you excluded it"
        case .outside(.TRANSFER):
            let own = book.root(t.accountLast4)
            let other = peer.flatMap { book.root($0.accountLast4) } ?? decision.target
            var path = ""
            if let a = own, let b = other, a.key != b.key {
                let (from, to) = t.direction == .DEBIT ? (a, b) : (b, a)
                path = " (\(from.shortName) → \(to.shortName))"
            }
            text = "Not counted: transfer between your accounts" + path
        case .outside(.CARD_BILL):
            text = "Not counted: credit card bill payment" + (bill?.card.map { " for \($0.shortName)" } ?? "")
        case .outside(.WALLET): text = "Not counted: wallet top-up"
        case .outside(let c):
            // Not in the spec's list: a category picked by hand that no total takes.
            text = "Not counted: money \(t.direction == .CREDIT ? "in" : "out") marked as \(c.label)"
        }
        let icon: String
        switch view.counting {
        case .spending, .income, .refund: icon = "checkmark.circle"
        default: icon = "minus.circle"
        }
        return ExplainLine(kind: .counted, text: text, icon: icon)
    }

    // MARK: category

    @MainActor
    private static func category(_ t: TxnEntity, decision: AccountRules.Decision, repo: Repository) -> ExplainLine {
        let label = t.category.label
        let name = t.displayName
        let other = decision.target?.shortName
        let why: String?
        if t.categoryLocked {
            if let cp = t.counterparty, repo.overrides[Similarity.key(cp)] == t.category {
                why = ", because you set all \(name) payments to \(label)"
            } else { why = ", because you set it" }
        } else if decision.category != t.category {
            // Set by something the rules don't re-derive (a restored or older row): no claim.
            why = nil
        } else {
            switch decision.why {
            case .categorizer(.rule): why = ", from merchant \(name)"
            case .categorizer(.override): why = ", because you set all \(name) payments to \(label)"
            case .categorizer(.credit): why = ", because money came in"
            case .categorizer(.noName): why = ", no merchant name to go by"
            case .categorizer(.person): why = ", because \(name) looks like a person"
            case .categorizer(.unknown): why = ", no rule matched \(name)"
            case .categorizer(.kind): why = ", because the message says \(t.kind.label.lowercased())"
            case .categorizer(.transfer): why = nil
            case .offset: why = ", because it offsets an earlier payment"
            case .linked: why = ", because it pairs with an entry on \(other ?? "your other account")"
            case .namedAccount: why = ", because the message names \(other.map { "your \($0)" } ?? "your account")"
            case .selfId: why = ", because it names you (your name or UPI ID)"
            case .accountType: why = ", because of the account's type"
            case .cardBillWords: why = ", because the payee is a credit card bill"
            case .mealCard: why = " (meal card spend)"
            }
        }
        return ExplainLine(kind: .category, text: label + (why ?? ""), icon: "tag", action: .changeCategory)
    }

    // MARK: account

    private static func account(_ t: TxnEntity, book: AccountBook) -> [ExplainLine] {
        guard let a = book.account(t.accountLast4) else { return [] }
        var text = a.fullName
        if let root = book.root(t.accountLast4), root.key != a.key { text += ", linked debit card of \(root.displayName)" }
        return [ExplainLine(kind: .account, text: text, icon: a.type.icon, action: .openAccount(key: a.key))]
    }

    // MARK: links

    @MainActor
    private static func links(_ t: TxnEntity, peer: TxnEntity?, bill: CardBill?, repo: Repository, words: ExplainWords) -> [ExplainLine] {
        var out: [ExplainLine] = []
        func add(_ text: String, _ id: Int64?) {
            out.append(ExplainLine(kind: .link, text: text, icon: "arrow.left.arrow.right", action: id.map { .openTxn($0) }))
        }
        let refundWord = { (x: TxnEntity) in x.kind == .REVERSAL ? "Reversal" : "Refund" }
        if let o = t.offsetOfId, let orig = repo.txns[o] {
            add("\(refundWord(t)) of \(ExplainWords.money(orig)) on \(words.date(orig.timestamp))", orig.id)
        }
        for r in repo.txns.values.filter({ $0.offsetOfId == t.id }).sorted(by: { $0.timestamp < $1.timestamp }) {
            add("\(refundWord(r) == "Reversal" ? "Reversed" : "Refunded"): \(Amounts.format(r.amountPaise)) on \(words.date(r.timestamp))", r.id)
        }
        // The card's own "payment received" names no statement to pay toward from the other side.
        if let s = bill?.statement, t.direction == .DEBIT || peer == nil {
            let card = bill?.card?.bank ?? s.issuer
            add("Paid toward \(card) card statement of \(words.date(s.timestamp))", peer?.id)
        } else if let p = peer {
            let account = repo.book.root(p.accountLast4)?.shortName
            let side = p.direction == .CREDIT ? "credit" : "debit"
            add((t.category == .CARD_BILL ? "Linked card bill payment: " : "Linked transfer: ")
                + side + (account.map { " on \($0)" } ?? ""), p.id)
        }
        return out
    }

    // MARK: recurring

    @MainActor
    private static func recurring(_ t: TxnEntity, repo: Repository) -> [ExplainLine] {
        // The same cache entry Upcoming and Insights use.
        let all = repo.cached("recurring") { Insights().recurring(repo.views) }
        guard let r = all.first(where: { $0.ids.contains(t.id) }) else { return [] }
        let every: String
        switch r.intervalDays {
        case 7: every = "weekly"
        case 14: every = "fortnightly"
        case 30: every = "monthly"
        case 91: every = "quarterly"
        default: every = "yearly"
        }
        return [ExplainLine(kind: .recurring, text: "Part of a \(every) pattern: \(r.merchant) about \(Amounts.format(r.typicalPaise)), \(r.occurrences) times",
                            icon: "repeat", action: .drill(Insights.recurringIdsFilter([r], title: r.merchant, subtitle: "The regular payments")))]
    }

    // MARK: reconciled

    @MainActor
    private static func reconciled(_ t: TxnEntity, repo: Repository, words: ExplainWords) -> [ExplainLine] {
        guard let last4 = t.accountLast4 else { return [] }
        let day = EpochDay.from(ms: t.timestamp, zone: repo.zone)
        let book = repo.book
        let marks = repo.reconciliations.values.filter { $0.throughDay >= day && ReconScope(key: $0.accountKey, book: book).contains(last4) }
        guard let mark = marks.max(by: { ($0.throughDay, $1.accountKey) < ($1.throughDay, $0.accountKey) }) else { return [] }
        let statement = repo.statementImports(for: mark.accountKey).contains { s in s.period.map { $0.contains(day) || $0.toDay == mark.throughDay } ?? false }
        let bank = book.account(AccountKeys.last4(mark.accountKey))?.bank
        let with = statement ? " with \(bank.flatMap { $0 == "Account" ? nil : "\($0) " } ?? "")statement" : ""
        return [ExplainLine(kind: .reconciled, text: "Reconciled\(with) through \(words.epochDay(mark.throughDay))",
                            icon: "checkmark.seal", action: .openAccount(key: mark.accountKey))]
    }

    // MARK: open questions

    @MainActor
    private static func questions(_ t: TxnEntity, repo: Repository, words: ExplainWords) -> [ExplainLine] {
        repo.openReviews.reversed().compactMap { rv in
            guard rv.txnId == t.id || rv.otherTxnId == t.id,
                  let o = repo.txns[rv.txnId == t.id ? rv.otherTxnId : rv.txnId] else { return nil }
            let sameDay = Matcher.dayOf(o.timestamp, repo.zone) == Matcher.dayOf(t.timestamp, repo.zone)
            let when = sameDay && o.timeKnown ? "at \(words.time(o.timestamp))" : "on \(words.date(o.timestamp))"
            let text = rv.asTransfer
                ? "Possibly a transfer between your accounts, with \(ExplainWords.money(o)) \(when)"
                : "Possible duplicate of \(ExplainWords.money(o)) \(when)"
            return ExplainLine(kind: .question, text: text, icon: "questionmark.circle", action: .review(rv.id))
        }
    }
}

// MARK: check for duplicates, one transaction (spec section 2)

struct DuplicateCheck: Equatable {
    struct Suspect: Equatable, Identifiable {
        let otherId: Int64
        /// The balances show one payment.
        let proven: Bool
        let evidenceFor: [String]
        let evidenceAgainst: [String]
        /// The open question about this pair, if there is one.
        var reviewId: Int64? = nil
        var id: Int64 { otherId }
    }

    struct RuledOut: Equatable, Identifiable {
        let otherId: Int64
        /// "₹450 Swiggy on 23 Dec: different day and the balance shows two payments".
        let text: String
        var id: Int64 { otherId }
    }

    var suspects: [Suspect] = []
    /// Candidates that aren't the same payment, closest in time first.
    var ruledOut: [RuledOut] = []

    static let NONE = "No duplicates found"
    /// Nothing else of this amount nearby.
    static let NO_CANDIDATES = "No other payment of this amount within 3 days."
}

extension Explain {
    /// The words for why `other` isn't the same payment as `t`.
    static func ruledOutText(_ why: [Matcher.RuledOut], _ t: TxnEntity, _ other: TxnEntity, words: ExplainWords) -> String {
        let sameDay = Matcher.dayOf(t.timestamp, words.zone) == Matcher.dayOf(other.timestamp, words.zone)
        let apart = sameDay ? "\(ExplainWords.gap(t.timestamp - other.timestamp)) apart" : "different day"
        var parts: [String] = []
        for w in why {
            let p: String
            switch w {
            case .days, .farApart, .orderWindow: p = apart
            case .balanceTwo: p = "the balance shows two payments"
            case .reference: p = "different reference numbers"
            case .account: p = "different accounts"
            case .sameFeed:
                // Says little next to a sharper reason ("different day and the balance …").
                if why.count > 1 { continue }
                p = "two separate messages of the same kind"
            case .saidDifferent: p = "you said these are different payments"
            case .answered: p = "you already kept these separate"
            case .differentMerchant: p = "different merchant names"
            case .notEnough: p = sameDay ? "nothing besides the amount matches" : apart
            case .linked: p = "they are already linked (a transfer or a refund)"
            case .adjustment: p = "one is a reconciliation adjustment"
            case .failed: p = "one of them failed"
            case .amount: p = "different amounts"
            case .direction: p = "one is money in, the other money out"
            }
            if !parts.contains(p) { parts.append(p) }
        }
        return "\(ExplainWords.money(other)) on \(words.date(other.timestamp)): \(parts.joined(separator: " and "))"
    }

    /// What speaks for and against one payment.
    @MainActor
    static func evidence(_ a: Matcher.Candidate, _ b: Matcher.Candidate, proven: Bool, repo: Repository) -> (pro: [String], con: [String]) {
        let book = repo.book
        let e = repo.duplicateEvidence
        var pro = ["Same amount"], con: [String] = []
        if !a.refs.isDisjoint(with: b.refs), let ref = a.refs.intersection(b.refs).sorted().first { pro.append("Same reference \(ref)") }
        if proven { pro.append("The balance shows one payment") }
        else if b.records.contains(where: { Matcher.balanceVerdict($0, a, book: book, evidence: e).verdict == .same }) { pro.append("The balance moved only once") }
        if !a.accounts.isEmpty && !b.accounts.isEmpty { pro.append("Same account") } else { con.append("One of them names no account") }
        let gap = abs(a.timestamp - b.timestamp)
        let timed = a.records.contains(where: \.timeKnown) && b.records.contains(where: \.timeKnown)
        if Matcher.dayOf(a.timestamp, repo.zone) != Matcher.dayOf(b.timestamp, repo.zone) { con.append("Different day") }
        else if !timed { pro.append("Same day") }
        else if gap <= Matcher.LIVE_WINDOW_MS { pro.append("\(ExplainWords.gap(gap).capitalizedFirst) apart") }
        else { con.append("\(ExplainWords.gap(gap).capitalizedFirst) apart") }
        let names = [a, b].map { $0.records.compactMap(\.counterparty).first }
        if let x = names[0], let y = names[1] {
            let similarity = b.records.map { Matcher.nameSimilarity($0, a, e) }.max() ?? 0
            let pair = "\(Categorizer.displayName(x)), \(Categorizer.displayName(y))"
            if similarity >= 0.8 { pro.append("Same merchant (\(pair))") }
            else if similarity >= 0.5 { pro.append("Similar merchant names (\(pair))") }
            else { con.append("Different merchant names (\(pair))") }
        }
        return (pro, con)
    }
}

extension String {
    var capitalizedFirst: String { prefix(1).uppercased() + dropFirst() }
}

// MARK: plain-language summary (spec section 3)

enum ExplainSummary {
    private static let NUMBER = Rx(#"\d+(?:,\d+)*(?:\.\d+)?"#)
    private static let MONEY_AFTER = Rx(Amounts.NUM + #"\s*(?:rupees?|rs\b|inr|₹)"#, ignoreCase: true)
    private static let SCALE = Rx(#"\b(?:hundred|thousand|lakhs?|crores?|million)\b"#, ignoreCase: true)

    private static let SPELLED = Rx(#"\b[a-z]+[\s-]+rupees?\b"#, ignoreCase: true)

    private static func value(_ s: String) -> Int64? { Amounts.toPaise(s.replacingOccurrences(of: ",", with: "")) }

    /// Numbers written as money ("₹450", "Rs. 450", "450 rupees"), in paise.
    private static func money(_ text: String) -> Set<Int64> {
        Set((Amounts.CURRENCY_AMOUNT.findAll(text) + MONEY_AFTER.findAll(text)).compactMap { value($0.g(1)) })
    }

    /// The model's text, or nil when it says an amount (or any number) the lines don't.
    static func validate(_ summary: String?, lines: [String]) -> String? {
        guard let s = summary?.collapseSpaces().trimmed, !s.isEmpty else { return nil }
        let source = lines.joined(separator: "\n")
        if !money(s).isSubset(of: money(source)) { return nil }
        // A bare number must be in the lines too ("about 650" when the lines say ₹649).
        let numbers = { (t: String) in Set(NUMBER.findAll(t).compactMap { value($0.g(0)) }) }
        if !numbers(s).isSubset(of: numbers(source)) { return nil }
        // "five hundred rupees", "2 lakh".
        let scales = { (t: String) in Set(SCALE.findAll(t).map { $0.g(0).lowercased() }) }
        if !scales(s).isSubset(of: scales(source)) { return nil }
        // "fifty rupees": an amount spelled out. Before "rupees" only a number is checked above.
        let spelled = { (t: String) in Set(SPELLED.findAll(t).map { $0.g(0).lowercased() }) }
        if !spelled(s).isSubset(of: spelled(source)) { return nil }
        return s
    }

    /// Asks the model about the line texts only. Nil when unavailable, failed or not trustworthy.
    static func make(_ lines: [ExplainLine], reader: MessageReader) async -> String? {
        guard reader.isAvailable(), !lines.isEmpty else { return nil }
        let texts = lines.map(\.text)
        // The error may quote the prompt: nothing is logged.
        let out = try? await reader.summarize(lines: texts)
        return validate(out ?? nil, lines: texts)
    }
}
