import Foundation

/// Merchant identity (docs/specs/smarter-duplicates.md §2): brand ↔ legal names ↔ UPI handles, and
/// payment gateways, which are not merchants. The data is testdata/merchant-aliases.json, shared
/// with Android and bundled as it is; its format is documented in the spec.
final class MerchantAliases: @unchecked Sendable {
    static let shared: MerchantAliases = {
        guard let url = Bundle.main.url(forResource: "merchant-aliases", withExtension: "json"),
              let data = try? Data(contentsOf: url), let a = MerchantAliases(data: data) else { return MerchantAliases() }
        return a
    }()

    struct File: Decodable {
        struct Brand: Decodable { let brand: String; let names: [String]; let prefixes: [String]; let upi: [String] }
        struct Gateways: Decodable { let names: [String]; let filler: [String] }
        let noise: [String]; let brands: [Brand]; let gateways: Gateways
    }

    /// What one counterparty string says about the merchant.
    struct Identity {
        /// Only a payment gateway: neither a match nor a mismatch.
        var gatewayOnly = false
        var brand: String? = nil
        /// The name without gateway words, for the plain similarity.
        var name: String
    }

    private(set) var file: File? = nil
    private var noise: Set<String> = []
    private var exact: [String: String] = [:]
    private var prefixes: [([String], String)] = []
    private var handles: [(String, String)] = []
    private var gatewayPhrases: [[String]] = []
    private var filler: Set<String> = []
    private let lock = NSLock()
    private var memo: [String: Identity] = [:]

    var isEmpty: Bool { exact.isEmpty }

    init() {}

    init?(data: Data) {
        guard let f = try? JSONDecoder().decode(File.self, from: data) else { return nil }
        file = f
        noise = Set(f.noise)
        for b in f.brands {
            for n in b.names { exact[tokens(n).joined(separator: " ")] = b.brand }
            for p in b.prefixes {
                let t = tokens(p)
                if !t.isEmpty { prefixes.append((t, b.brand)); exact[t.joined(separator: " ")] = b.brand }
            }
            for h in b.upi { handles.append((h.lowercased(), b.brand)) }
        }
        // Longest first, so the most specific phrase decides.
        prefixes.sort { $0.0.count > $1.0.count }
        handles.sort { $0.0.count > $1.0.count }
        gatewayPhrases = f.gateways.names.map(tokens).filter { !$0.isEmpty }.sorted { $0.count > $1.count }
        filler = Set(f.gateways.filler)
    }

    /// Lower-case words of letters and digits, without company-suffix noise.
    func tokens(_ s: String) -> [String] {
        s.lowercased().split(whereSeparator: { !($0.isLetter || $0.isNumber) }).map(String.init).filter { !noise.contains($0) }
    }

    func identity(_ raw: String) -> Identity {
        lock.lock(); defer { lock.unlock() }
        if let hit = memo[raw] { return hit }
        let out = read(raw)
        memo[raw] = out
        return out
    }

    private func read(_ raw: String) -> Identity {
        var out = Identity(name: raw)
        // A UPI ID: the part before "@" is the handle.
        var local = raw.lowercased().trimmingCharacters(in: .whitespaces)
        let isHandle = local.contains("@")
        if isHandle { local = String(local.prefix { $0 != "@" }) }
        var t = tokens(local)
        var gateway = false
        var rest = t
        for phrase in gatewayPhrases {
            var i = 0
            while i + phrase.count <= rest.count {
                if Array(rest[i..<(i + phrase.count)]) == phrase { rest.removeSubrange(i..<(i + phrase.count)); gateway = true } else { i += 1 }
            }
        }
        if gateway {
            if rest.allSatisfy({ filler.contains($0) }) { out.gatewayOnly = true; return out }
            t = rest
            out.name = rest.joined(separator: " ")
        }
        if isHandle && !gateway {
            // The stem itself, or followed by digits or a separator: "swiggy8@ybl", "zomato-order@hdfc".
            for (stem, brand) in handles where local.hasPrefix(stem) {
                let tail = local.dropFirst(stem.count)
                if tail.isEmpty || tail.first.map({ "._-".contains($0) }) == true || tail.allSatisfy(\.isNumber) { out.brand = brand; return out }
            }
        }
        if let b = exact[t.joined(separator: " ")] { out.brand = b; return out }
        out.brand = prefixes.first { t.count >= $0.0.count && Array(t.prefix($0.0.count)) == $0.0 }?.1
        return out
    }

    /// The key learned pairs are stored under: the name's words (a UPI ID's handle) without
    /// company suffixes, letters a–z only. Unlike `Similarity.key` it keeps words such as "retail",
    /// so "SS Retail" and "SS Services" stay two merchants.
    func key(_ name: String) -> String {
        var n = name.lowercased()
        if n.contains("@") { n = String(n.prefix { $0 != "@" }) }
        return String(tokens(n).joined().filter { ("a"..."z").contains($0) })
    }

    /// Four or more digits in a row: a QR code, terminal or order number.
    static func hasNumber(_ name: String) -> Bool { NUMBERED.contains(name) }
    private static let NUMBERED = Rx(#"\d{4}"#)

    /// 0–1, like `Similarity.merchant`, but knowing brands, gateways and the pairs the user confirmed.
    func similarity(_ a: String, _ b: String, learned: Set<MerchantPair.Key> = []) -> Double {
        let x = identity(a), y = identity(b)
        if x.gatewayOnly || y.gatewayOnly { return 0 }
        if let bx = x.brand, bx == y.brand { return 1 }
        if !learned.isEmpty && learned.contains(MerchantPair.Key(key(a), key(b))) { return 1 }
        return Similarity.merchant(x.name, y.name)
    }

    /// The keys worth remembering for two names the user called the same (or different) payment:
    /// nil for empty or equal keys, a gateway, or names the table already knows as one brand.
    func pairKey(_ a: String, _ b: String) -> MerchantPair.Key? {
        let x = identity(a), y = identity(b)
        let ka = key(a), kb = key(b)
        if x.gatewayOnly || y.gatewayOnly || ka.count < 3 || kb.count < 3 || ka == kb { return nil }
        if let bx = x.brand, bx == y.brand { return nil }
        return MerchantPair.Key(ka, kb)
    }
}

/// A row of `merchant_aliases`: two merchant keys the user said are one (`same`) or are not.
struct MerchantPair: Equatable {
    struct Key: Hashable {
        let a: String, b: String
        init(_ x: String, _ y: String) { a = min(x, y); b = max(x, y) }
    }

    var a: String
    var b: String
    var createdAt: Int64
    var same: Bool = true
    /// Known-different pairs only: the amount and day the user answered about.
    var amountPaise: Int64 = 0
    var day: Int64 = 0

    var key: Key { Key(a, b) }
}
