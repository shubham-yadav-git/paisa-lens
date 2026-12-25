import Foundation
import Combine

/// Asks the on-device model about open "Same payment?" questions, one at a time, cancellable.
/// Answers stay in memory, by the two transactions' record hashes; they are not backed up.
@MainActor
final class AIPairQueue: ObservableObject {
    @Published private(set) var hints: [String: AIPairHint] = [:]
    @Published private(set) var isRunning = false
    /// Pairs already asked (also the ones with no answer), and ones the user stopped.
    private var asked: Set<String> = []
    private var task: Task<Void, Never>?
    private var generation = 0

    static func key(_ review: ReviewEntity, _ repo: Repository) -> String { key(review.otherTxnId, review.txnId, repo) }

    static func key(_ a: Int64, _ b: Int64, _ repo: Repository) -> String {
        [a, b].map { repo.records(of: $0).map(\.p.rawHash).sorted().joined(separator: "+") }.sorted().joined(separator: "|")
    }

    static func side(_ txnId: Int64, _ repo: Repository) -> PairSide? {
        let recs = repo.records(of: txnId).map(\.p)
        // The statement row's text when there is one: it has the narration.
        guard let t = repo.txns[txnId], let r = recs.first(where: { $0.source == .STATEMENT }) ?? recs.first else { return nil }
        return PairSide(text: String(r.raw.prefix(500)), amountPaise: t.amountPaise, timestamp: t.timestamp, timeKnown: t.timeKnown,
                        merchant: t.counterparty, ref: t.ref)
    }

    func hint(_ review: ReviewEntity, _ repo: Repository) -> AIPairHint? {
        hints.isEmpty ? nil : hints[Self.key(review, repo)]
    }

    /// The hint for any two transactions (the per-transaction check).
    func hint(_ a: Int64, _ b: Int64, _ repo: Repository) -> AIPairHint? {
        hints.isEmpty ? nil : hints[Self.key(a, b, repo)]
    }

    /// Asks about one pair that has no question yet. Answered pairs aren't asked again.
    func ask(_ a: Int64, _ b: Int64, _ repo: Repository, reader: MessageReader) async {
        let key = Self.key(a, b, repo)
        guard reader.isAvailable(), !asked.contains(key), let x = Self.side(a, repo), let y = Self.side(b, repo) else { return }
        asked.insert(key)
        let g = generation
        // The error may quote the prompt: nothing is logged.
        let answer = try? await reader.compare(x, y)
        // The sheet closed mid-request: ask again next time.
        if Task.isCancelled { asked.remove(key); return }
        if generation == g, let o = answer ?? nil { hints[key] = AIPairHint(o, x, y) }
    }

    /// Starts on the questions not asked yet; a run in progress picks up new ones itself.
    func run(_ repo: Repository, reader: MessageReader) {
        guard task == nil, reader.isAvailable(), next(repo) != nil else { return }
        isRunning = true
        let g = generation
        task = Task { [weak self] in
            while let self, self.generation == g, !Task.isCancelled {
                guard let n = self.next(repo) else { break }
                self.asked.insert(n.key)
                do {
                    let o = try await reader.compare(n.a, n.b)
                    guard self.generation == g else { return }
                    if let o { self.hints[n.key] = AIPairHint(o, n.a, n.b) }
                } catch {
                    // The error may quote the prompt: nothing is logged.
                    if self.generation != g { return }
                }
            }
            if let self, self.generation == g { self.task = nil; self.isRunning = false }
        }
    }

    private func next(_ repo: Repository) -> (key: String, a: PairSide, b: PairSide)? {
        for r in repo.openReviews.reversed() where !r.asTransfer {
            let key = Self.key(r, repo)
            if !asked.contains(key), let a = Self.side(r.otherTxnId, repo), let b = Self.side(r.txnId, repo) { return (key, a, b) }
        }
        return nil
    }

    /// Tests: waits for the run to finish.
    func wait() async { await task?.value }

    func cancel() {
        generation += 1
        task?.cancel()
        task = nil
        isRunning = false
    }

    /// Wipe / restore / toggle off.
    func reset() {
        cancel()
        hints = [:]
        asked = []
    }
}
