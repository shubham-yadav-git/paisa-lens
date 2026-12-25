import Foundation
import Combine

/// "Read with on-device AI" for skipped messages: one at a time, cancellable, progress "12 of 40".
/// Results stay in memory until the user taps Add / Not a transaction / Edit. Never logs text.
@MainActor
final class AIReadQueue: ObservableObject {
    enum Item: Equatable {
        case reading
        case ready(ParsedRecord)
        case rejected(AIValidation.Reason)
        case failed
    }

    @Published private(set) var results: [Int64: Item] = [:]
    /// (done, total) while "Read all" runs.
    @Published private(set) var progress: (done: Int, total: Int)?
    private var task: Task<Void, Never>?
    /// Bumped by cancel/reset: a task suspended in `read` that resumes later must not touch state.
    private var generation = 0

    var isRunning: Bool { task != nil }

    func read(_ u: UnparsedEntity, reader: MessageReader, zone: TimeZone = .current) {
        guard task == nil else { return }
        let g = generation
        task = Task { [weak self] in
            await self?.readOne(u, reader: reader, zone: zone, generation: g)
            if self?.generation == g { self?.task = nil }
        }
    }

    func readAll(_ list: [UnparsedEntity], reader: MessageReader, zone: TimeZone = .current) {
        guard task == nil, !list.isEmpty else { return }
        progress = (0, list.count)
        let g = generation
        task = Task { [weak self] in
            for (i, u) in list.enumerated() {
                if Task.isCancelled || self?.generation != g { return }
                await self?.readOne(u, reader: reader, zone: zone, generation: g)
                if self?.generation == g { self?.progress = (i + 1, list.count) }
            }
            if self?.generation == g { self?.progress = nil; self?.task = nil }
        }
    }

    func cancel() {
        generation += 1
        task?.cancel()
        task = nil
        progress = nil
        for (k, v) in results where v == .reading { results[k] = nil }
    }

    /// Wipe / restore: finished readings hold message text and are keyed by ids that may be reused.
    func reset() {
        cancel()
        results = [:]
    }

    func forget(_ id: Int64) { results[id] = nil }

    /// Reads one message and checks the answer against its text (the model is never trusted blindly).
    func readOne(_ u: UnparsedEntity, reader: MessageReader, zone: TimeZone, generation g: Int? = nil) async {
        let g = g ?? generation
        guard generation == g, !Task.isCancelled else { return }
        results[u.id] = .reading
        do {
            let c = try await reader.read(text: u.body, sender: u.sender, timestamp: u.timestamp)
            guard generation == g else { return }
            if Task.isCancelled { results[u.id] = nil; return }
            guard let c else { results[u.id] = .failed; return }
            switch AIValidation.validate(c, text: u.body, sender: u.sender, timestamp: u.timestamp, rawHash: u.rawHash, zone: zone) {
            case .accepted(let r): results[u.id] = .ready(r)
            case .rejected(let why): results[u.id] = .rejected(why)
            }
        } catch {
            // The error may quote the prompt: nothing is logged.
            guard generation == g else { return }
            results[u.id] = Task.isCancelled ? nil : .failed
        }
    }
}
