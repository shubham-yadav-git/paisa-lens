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
