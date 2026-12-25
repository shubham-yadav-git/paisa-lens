import Foundation
#if canImport(FoundationModels)
import FoundationModels
#endif

/// Apple's on-device language model (Foundation Models, iOS 26+ with Apple Intelligence). Only
/// `SystemLanguageModel.default` is used: it runs on this iPhone and never on a server. The app
/// still targets iOS 17; on older systems or unsupported phones this reports `.notSupported`
/// and the AI options stay hidden. Nothing here logs message text.
struct AppleMessageReader: MessageReader {
    func availability() -> AIAvailability {
        #if canImport(FoundationModels)
        if #available(iOS 26, *) {
            switch SystemLanguageModel.default.availability {
            case .available: return .available
            case .unavailable(.deviceNotEligible): return .notSupported
            case .unavailable(.appleIntelligenceNotEnabled): return .notEnabled
            case .unavailable(.modelNotReady): return .downloading
            case .unavailable: return .unavailable
            }
        }
        #endif
        return .notSupported
    }

    func read(text: String, sender: String, timestamp: Int64) async throws -> AICandidate? {
        #if canImport(FoundationModels)
        if #available(iOS 26, *) {
            guard case .available = SystemLanguageModel.default.availability else { return nil }
            // A fresh session per message: no message ever sees another's text.
            let session = LanguageModelSession(model: SystemLanguageModel.default, instructions: Self.instructions)
            let out = try await session.respond(to: "Message from \(sender):\n\(text)", generating: AIReadOut.self).content
            return out.candidate
        }
        #endif
        return nil
    }

    func compare(_ a: PairSide, _ b: PairSide) async throws -> AIPairOpinion? {
        #if canImport(FoundationModels)
        if #available(iOS 26, *) {
            guard case .available = SystemLanguageModel.default.availability else { return nil }
            let session = LanguageModelSession(model: SystemLanguageModel.default, instructions: Self.pairInstructions)
            let out = try await session.respond(to: "\(Self.describe(a, "A"))\n\(Self.describe(b, "B"))", generating: AIPairOut.self).content
            return AIPairOpinion(samePayment: out.samePayment, sameMerchant: out.sameMerchant, confidence: out.confidence, reason: out.reason)
        }
        #endif
        return nil
    }

    func summarize(lines: [String]) async throws -> String? {
        #if canImport(FoundationModels)
        if #available(iOS 26, *) {
            guard case .available = SystemLanguageModel.default.availability else { return nil }
            let session = LanguageModelSession(model: SystemLanguageModel.default, instructions: Self.summaryInstructions)
            return try await session.respond(to: lines.map { "- \($0)" }.joined(separator: "\n")).content
        }
        #endif
        return nil
    }

    static let summaryInstructions = """
    You get facts about one transaction in a money app. Say in one or two short, plain sentences \
    how the app treats it and why. Use only these facts. Copy amounts, dates and names exactly; \
    never add, compute or round a number.
    """

    static func describe(_ s: PairSide, _ name: String) -> String {
        let when = Clock.date(s.timestamp).formatted(date: .abbreviated, time: s.timeKnown ? .shortened : .omitted)
        return "Record \(name): \(Amounts.format(s.amountPaise)), \(when)\n\(s.text)"
    }

    static let pairInstructions = """
    You see two records from India (bank message, UPI notification or statement row) with the same amount. \
    Say whether they describe one payment or two, and whether they name the same merchant \
    (a company's legal name and its brand are the same merchant; a payment gateway is not a merchant). \
    Answer unsure when the text doesn't show it. confidence is from 0 to 1.
    """

    static let instructions = """
    You read one bank, UPI or card message from India and say whether money actually moved. \
    Copy values exactly as they are written in the message; never invent or compute them. \
    OTPs, offers, reminders, due-date notices, balance-only alerts and statements are not transactions. \
    amount: the transaction amount as written (not the balance or the card limit). \
    direction: DEBIT if money left the account, CREDIT if it came in. \
    merchant: the payee or payer name as written, if any. accountLast4: the account or card digits shown, if any. \
    confidence: how sure you are, from 0 to 1.
    """
}

#if canImport(FoundationModels)
@available(iOS 26, *)
@Generable
struct AIPairOut {
    @Guide(description: "Whether both records are one payment", .anyOf(["yes", "no", "unsure"]))
    var samePayment: String
    @Guide(description: "Whether both name the same merchant", .anyOf(["yes", "no", "unsure"]))
    var sameMerchant: String
    @Guide(description: "Confidence from 0 to 1", .range(0...1))
    var confidence: Double
    @Guide(description: "The main reason", .anyOf(["same merchant name", "merchant legal name", "same reference", "different merchant",
                                                  "different time", "gateway only", "unsure"]))
    var reason: String
}

@available(iOS 26, *)
@Generable
struct AIReadOut {
    @Guide(description: "True only if money actually moved in this message")
    var isTransaction: Bool
    @Guide(description: "Transaction amount exactly as written, e.g. 1,250.00")
    var amount: String?
    @Guide(description: "DEBIT or CREDIT", .anyOf(["DEBIT", "CREDIT"]))
    var direction: String?
    @Guide(description: "Payee or payer name exactly as written")
    var merchant: String?
    @Guide(description: "Date exactly as written, if any")
    var date: String?
    @Guide(description: "Last digits of the account or card as written")
    var accountLast4: String?
    @Guide(description: "What happened", .anyOf(["payment", "refund", "reversal", "failed", "bill payment", "cash withdrawal"]))
    var kind: String?
    @Guide(description: "Confidence from 0 to 1", .range(0...1))
    var confidence: Double

    var candidate: AICandidate {
        AICandidate(isTransaction: isTransaction, amount: amount, direction: direction, merchant: merchant, date: date,
                    accountLast4: accountLast4, kind: kind, confidence: confidence)
    }
}
#endif
