import Foundation

/// Bank alert and order confirmation emails handed over by the "Log email" Shortcut.
///
/// A Shortcuts Email automation can fire for every email of an account, so this is strict:
/// anything that isn't clearly a bank transaction alert or an order confirmation is dropped in
/// memory and never stored. Emails never go to the review queue: newsletters are too noisy.
///
/// Records use existing sources so backups stay compatible with Android:
/// - bank alerts become `.NOTIFICATION` records (they arrive within minutes of the SMS, so the
///   matcher links them to it as a second source of the same payment);
/// - order confirmations become `.ORDER` records, linked to their payment by amount and time.
enum EmailParser {
    static let SENDER_PREFIX = "email:"
    /// Emails are cut to this length after cleaning: alerts put the transaction at the top.
    static let MAX_CHARS = 4000

    /// Subjects of marketing and account mail that mention money but aren't a transaction.
    private static let IGNORE_SUBJECT = Rx(#"\boffers?\b|\bsale\b|\bdeals?\b|cashback up to|pre-?approved|eligible|apply now|\bwin\b|statement|\bdue\b|reminder|password|\botp\b|verification|newsletter|webinar"#, ignoreCase: true)
    /// Sentences in alert emails that aren't about the transaction: safety footers, disclaimers,
    /// cross-sell lines. They would trip the SMS filters (OTP, offer, click), so they're removed.
    private static let NOISE_SENTENCE = Rx(#"never share|do not share|don'?t share|not share your|beware|fraud|phishing|disclaimer|confidential|system[- ]generated|do not reply|don'?t reply|unsubscribe|privacy policy|terms (?:and|&) conditions|\boffers?\b|cashback|click|download (?:the|our)|call (?:us|our)|customer care|helpline|toll[- ]free|if you (?:have not|did not|didn'?t) (?:done|do|make|made|authori[sz]e)|report (?:it|this)|block your"#, ignoreCase: true)
    private static let SENTENCE_BREAK = Rx(#"(?<=[.!?])\s+(?=[A-Z])|\s*\n+\s*"#)

    /// Words an order confirmation uses. Delivery and shipping mails of the same order carry the
    /// same order id, so they collapse into one record by hash.
    private static let ORDER_WORDS = Rx(#"order (?:placed|confirmed|confirmation|summary|details|receipt)|thank(?:s| you) for (?:your )?(?:order|shopping)|your order\b|ordered:|invoice|payment receipt|booking (?:confirmed|confirmation)|e-?ticket|trip receipt|ride receipt"#, ignoreCase: true)
    /// Emails spell the reference out ("UPI transaction reference number is 436512345678").
    private static let LONG_REF = Rx(#"(?:utr|rrn|ref(?:erence)?)\b[^0-9]{0,40}(\d{12})\b"#, ignoreCase: true)
    private static let TAG = Rx(#"<[^>]{0,500}>"#)
    private static let STYLE = Rx(#"<(style|script|head)\b[\s\S]*?</\1>"#, ignoreCase: true)
    private static let EMAIL_ADDR = Rx(#"[A-Z0-9._%+\-]+@([A-Z0-9.\-]+\.[A-Z]{2,})"#, ignoreCase: true)

    /// Plain text from an email body that may be HTML.
    static func clean(_ body: String) -> String {
        var t = body
        if t.range(of: "<", options: .literal) != nil, TAG.contains(t) {
            t = STYLE.replace(t, with: " ")
            t = TAG.replace(t, with: " ")
            for (e, c) in [("&nbsp;", " "), ("&amp;", "&"), ("&#8377;", "₹"), ("&#x20b9;", "₹"), ("&rsquo;", "'"), ("&quot;", "\""), ("&lt;", "<"), ("&gt;", ">")] {
                t = t.replacingOccurrences(of: e, with: c, options: .caseInsensitive)
            }
        }
        return String(t.collapseSpaces().prefix(MAX_CHARS))
    }

    /// The email without footer, disclaimer and cross-sell sentences.
    static func essentials(_ body: String) -> String {
        var t = body.replacingOccurrences(of: "\r", with: "\n")
        if t.contains("<") { t = t.replacingOccurrences(of: "<br", with: "\n<br", options: .caseInsensitive)
                                  .replacingOccurrences(of: "</p>", with: "</p>\n", options: .caseInsensitive)
                                  .replacingOccurrences(of: "</tr>", with: "</tr>\n", options: .caseInsensitive) }
        let sentences = SENTENCE_BREAK.replace(t, with: "\u{1F}").components(separatedBy: "\u{1F}")
        let kept = sentences.map { clean($0) }.filter { !$0.isEmpty && !NOISE_SENTENCE.contains($0) }
        return String(kept.joined(separator: " ").prefix(MAX_CHARS))
    }

    /// The sender's domain ("alerts@hdfcbank.net" -> "hdfcbank.net"), or nil.
    static func domain(_ sender: String?) -> String? {
        guard let s = sender, let m = EMAIL_ADDR.find(s) else { return nil }
        return m.g(1).lowercased()
    }

    static func parse(sender: String?, subject: String?, body: String, timestamp: Int64) -> ParsedRecord? {
        let subj = subject.map { clean($0) } ?? ""
        let raw = clean(body)
        let full = subj.isEmpty ? raw : "\(subj) · \(raw)"
        if full.isEmpty { return nil }
        let dom = domain(sender)
        // Shortcuts may pass a display name ("HDFC Bank InstaAlerts"), exports an address.
        let name = sender.map { String($0.trimmed.lowercased().collapseSpaces().prefix(40)) }
        let from = SENDER_PREFIX + (dom ?? (name?.isEmpty == false ? name! : "unknown"))

        // 1. Order confirmation (checked first: order mails also say "paid", "UPI", "card").
        if ORDER_WORDS.contains(full) {
            // The sender's domain (amazon.in, swiggy.in) names the shop when the text doesn't.
            let hint = dom ?? sender?.trimmed
            let withShop = (hint?.isEmpty == false) ? "\(full) · \(hint!)" : full
            if var o = OrderParser.parse(withShop, timestamp: timestamp) {
                o.raw = String(full.prefix(2000))
                return o
            }
        }
        if IGNORE_SUBJECT.contains(subj) { return nil }
        let text = essentials(body)

        // 2. Bank alert: the SMS templates fit alert emails, which are the same text with a greeting.
        if case .parsed(var r) = SmsParser.parseUnattributed(sender: nil, body: text, timestamp: timestamp) {
            r.source = .NOTIFICATION
            r.sender = from
            r.rawHash = rawHashOf(.NOTIFICATION, from, 0, "\(subj)|\(raw)")
            r.raw = String(full.prefix(1000))
            if r.ref == nil { r.ref = LONG_REF.find(full)?.g(1) }
            return r
        }
        // Some alerts put the transaction only in the subject ("Rs.499 debited from A/c XX1234").
        if !subj.isEmpty, case .parsed(var r) = SmsParser.parseUnattributed(sender: nil, body: subj, timestamp: timestamp) {
            r.source = .NOTIFICATION
            r.sender = from
            r.rawHash = rawHashOf(.NOTIFICATION, from, 0, "\(subj)|\(raw)")
            r.raw = String(full.prefix(1000))
            if r.ref == nil { r.ref = LONG_REF.find(full)?.g(1) }
            return r
        }
        return nil
    }
}
