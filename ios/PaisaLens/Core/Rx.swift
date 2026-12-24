import Foundation

/// Thin wrapper over NSRegularExpression so the Kotlin (Java-syntax) patterns can be used verbatim.
/// Ranges are UTF-16 offsets, the same unit Kotlin uses, so index logic ports one-to-one.
struct Rx {
    let re: NSRegularExpression
    private let full: NSRegularExpression

    init(_ pattern: String, ignoreCase: Bool = false) {
        // A bad pattern is a programming error caught by the unit tests.
        let o: NSRegularExpression.Options = ignoreCase ? [.caseInsensitive] : []
        re = try! NSRegularExpression(pattern: pattern, options: o)
        full = try! NSRegularExpression(pattern: "^(?:" + pattern + ")$", options: o)
    }

    struct Match {
        let range: NSRange
        let groups: [String?]
        /// Group text, "" when the group did not take part (like Kotlin's groupValues).
        func g(_ i: Int) -> String { i < groups.count ? (groups[i] ?? "") : "" }
        var start: Int { range.location }
    }

    private func make(_ m: NSTextCheckingResult, _ ns: NSString) -> Match {
        var gs: [String?] = []
        for i in 0..<m.numberOfRanges {
            let r = m.range(at: i)
            gs.append(r.location == NSNotFound ? nil : ns.substring(with: r))
        }
        return Match(range: m.range, groups: gs)
    }

    func find(_ s: String) -> Match? {
        let ns = s as NSString
        guard let m = re.firstMatch(in: s, range: NSRange(location: 0, length: ns.length)) else { return nil }
        return make(m, ns)
    }

    func findAll(_ s: String) -> [Match] {
        let ns = s as NSString
        return re.matches(in: s, range: NSRange(location: 0, length: ns.length)).map { make($0, ns) }
    }

    func contains(_ s: String) -> Bool { find(s) != nil }

    /// Whole-string match (Kotlin `Regex.matches`).
    func matches(_ s: String) -> Bool {
        full.firstMatch(in: s, range: NSRange(location: 0, length: s.utf16Count)) != nil
    }

    func replace(_ s: String, with template: String) -> String {
        let ns = s as NSString
        return re.stringByReplacingMatches(in: s, range: NSRange(location: 0, length: ns.length), withTemplate: template)
    }
}

extension String {
    var utf16Count: Int { (self as NSString).length }
    func collapseSpaces() -> String { Rx("\\s+").replace(self, with: " ").trimmingCharacters(in: .whitespacesAndNewlines) }
    /// Kotlin `trim(vararg chars)`.
    func trimChars(_ chars: String) -> String {
        let set = Set(chars)
        var s = Substring(self)
        while let f = s.first, set.contains(f) { s.removeFirst() }
        while let l = s.last, set.contains(l) { s.removeLast() }
        return String(s)
    }
    var trimmed: String { trimmingCharacters(in: .whitespacesAndNewlines) }
}

extension Array {
    /// Group-by that keeps first-seen key order (Kotlin `groupBy` semantics).
    func orderedGroups<K: Hashable>(by key: (Element) -> K) -> [(K, [Element])] {
        var order: [K] = []
        var map: [K: [Element]] = [:]
        for e in self {
            let k = key(e)
            if map[k] == nil { order.append(k); map[k] = [] }
            map[k]!.append(e)
        }
        return order.map { ($0, map[$0]!) }
    }
}
