import Foundation

// On-device AI as a second opinion on pairs the rules can only ask about
// (docs/specs/smarter-duplicates.md §4). It never merges or splits: it orders the questions and
// adds a hint. Only reasons from the fixed list are shown, and only when the records support them.
// Nothing here logs message text.

/// One side of a pair as the model sees it. Amounts and times come from the records.
struct PairSide: Equatable, Sendable {
    var text: String
    var amountPaise: Int64
    var timestamp: Int64
    var timeKnown: Bool
    var merchant: String?
    var ref: String?
}

/// What the model said (fields as generated, not yet checked).
struct AIPairOpinion: Equatable, Sendable {
    /// "yes" / "no" / "unsure".
    var samePayment: String
    var sameMerchant: String
    /// 0–1.
    var confidence: Double
    var reason: String
}

/// The checked opinion.
struct AIPairHint: Equatable {
    enum Verdict: String { case yes, no, unsure }
    enum Reason: String, CaseIterable {
        case sameName = "same merchant name", legalName = "merchant legal name", sameRef = "same reference",
             differentMerchant = "different merchant", differentTime = "different time", gatewayOnly = "gateway only", unsure = "unsure"
    }

    var verdict: Verdict
    var reason: Reason?
    var confidence: Double

    static let MIN_CONFIDENCE = 0.5

    init(verdict: Verdict, reason: Reason? = nil, confidence: Double) {
        self.verdict = verdict; self.reason = reason; self.confidence = confidence
    }

    init(_ o: AIPairOpinion, _ a: PairSide, _ b: PairSide, aliases: MerchantAliases = .shared) {
        var v = Verdict(rawValue: o.samePayment.lowercased().trimmed) ?? .unsure
        let c = o.confidence.isFinite ? min(max(o.confidence, 0), 1) : 0
        if c < Self.MIN_CONFIDENCE { v = .unsure }
        let named = a.merchant != nil && b.merchant != nil
        var r = Reason(rawValue: o.reason.lowercased().trimmed)
        switch r {
        // A claim about merchants needs both names, and must agree with the verdict.
        case .sameName, .legalName: if !named || v == .no { r = nil }
        case .differentMerchant: if !named || v == .yes { r = nil }
        case .sameRef: if a.ref == nil || a.ref != b.ref { r = nil }
        case .differentTime: if a.timestamp == b.timestamp || v == .yes { r = nil }
        case .gatewayOnly:
            if ![a.merchant, b.merchant].compactMap({ $0 }).contains(where: { aliases.identity($0).gatewayOnly }) { r = nil }
        case .unsure, nil: r = nil
        }
        self.init(verdict: v, reason: r, confidence: c)
    }

    /// The line on the question card; nil when the model has nothing to say.
    var text: String? {
        let why = reason.map { " (\($0.rawValue))" } ?? ""
        switch verdict {
        case .yes: return "On-device AI: probably the same payment\(why)"
        case .no: return "On-device AI: probably two payments\(why)"
        case .unsure: return nil
        }
    }

    /// Likely-same first, likely-different last.
    var rank: Double {
        switch verdict {
        case .yes: 1 + confidence
        case .unsure: 0
        case .no: -1 - confidence
        }
    }

    /// Questions in the order to show them: by the hint's rank, otherwise as they were.
    static func order<T>(_ list: [T], hint: (T) -> AIPairHint?) -> [T] {
        list.enumerated().sorted { a, b in
            let x = hint(a.element)?.rank ?? 0, y = hint(b.element)?.rank ?? 0
            return x != y ? x > y : a.offset < b.offset
        }.map(\.element)
    }
}
