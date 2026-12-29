package com.shubhamy.paisalens.core

import com.shubhamy.paisalens.data.RecordEntity
import com.shubhamy.paisalens.data.ReviewEntity
import com.shubhamy.paisalens.data.TxnEntity
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs

// "Why this?" on a transaction's detail (docs/specs/explain-transaction.md). Every line comes from
// the rules the app itself uses (Matcher, AccountRules, Categorizer, TxnView, Cards, Insights,
// reconciliation marks): this file only asks them and words the answer. Read-only.
// Mirrors ios/PaisaLens/Core/Explain.swift.

data class ExplainLine(val kind: Kind, val text: String, val icon: Icon, val action: Action? = null) {
    /** [key] values are shared with iOS and the vectors (testdata/explain.json). */
    enum class Kind(val key: String) {
        SOURCE("source"), MERGE_REASON("merge_reason"), COUNTED("counted"), CATEGORY("category"), ACCOUNT("account"), LINK("link"),
        RECURRING("recurring"), RECONCILED("reconciled"), QUESTION("question"),
    }

    enum class Icon { SMS, NOTIFICATION, EMAIL, STATEMENT, ORDER, MANUAL, AI, MERGE, COUNTED, NOT_COUNTED, CATEGORY, ACCOUNT, CARD, WALLET, LINK, RECURRING, RECONCILED, QUESTION }

    sealed interface Action {
        /** Show the raw text of a record. */
        data class Raw(val recordId: Long) : Action
        data object ChangeCategory : Action
        data class OpenAccount(val key: String) : Action
        data class OpenTxn(val id: Long) : Action
        data class Drill(val filter: TxnFilter) : Action
        /** An open question, answered inline. */
        data class Review(val id: Long) : Action
    }
}

/** Dates and names as the explanation prints them: in the data's time zone and a fixed locale, so both platforms write the same words. */
class ExplainWords(val zone: ZoneId, val now: Long) {
    private fun at(ms: Long) = Instant.ofEpochMilli(ms).atZone(zone)

    /** "24 Dec", with the year when it isn't this one. */
    fun date(ms: Long): String = at(ms).format(if (at(ms).year == at(now).year) DAY else DAY_YEAR)
    fun epochDay(day: Long): String = date(LocalDate.ofEpochDay(day).atTime(12, 0).atZone(zone).toInstant().toEpochMilli())
    /** "6:10 pm". */
    fun time(ms: Long): String = at(ms).format(TIME).lowercase(Locale.US)
    /** "24 Dec, 9:15 pm", or the date alone when the time isn't known. */
    fun dateTime(ms: Long, timeKnown: Boolean): String = if (timeKnown) "${date(ms)}, ${time(ms)}" else date(ms)

    companion object {
        private val DAY = DateTimeFormatter.ofPattern("d MMM", Locale.US)
        private val DAY_YEAR = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.US)
        private val TIME = DateTimeFormatter.ofPattern("h:mm a", Locale.US)

        /** "₹450 Swiggy". */
        fun money(t: TxnEntity) = "${Amounts.format(t.amountPaise)} ${Categorizer.displayName(t.counterparty)}"

        /** "PhonePe" for a package name, "HDFCBK" for "AD-HDFCBK". */
        fun senderName(sender: String) = NotificationParser.APPS[sender] ?: Banks.clean(sender)

        fun gap(ms: Long): String {
            val minutes = abs(ms) / 60_000
            if (minutes < 1) return "less than a minute"
            if (minutes < 120) return "$minutes minute${if (minutes == 1L) "" else "s"}"
            return "${minutes / 60} hours"
        }
    }
}

/** A stored merge reason, decoded. */
data class MergeReason(val withHash: String?, val code: Matcher.MergeCode)

object Explain {

    /** Senders iOS gives pasted and shortcut messages (a restored iOS backup can carry them). */
    private const val PASTE_SENDER = "PASTED"
    private const val UNKNOWN_SENDER = "IOSMSG"
    private const val COMBINED_EARLIER = "Combined earlier"

    /** What the lines are made from: the repository's data for one transaction. */
    class State(
        val txn: TxnEntity,
        /** Oldest first. */
        val records: List<RecordEntity>,
        /** Every transaction, for links, card bills and recurring patterns. */
        val txns: List<TxnEntity>,
        val book: AccountBook,
        /** The rules' own answer for [txn]: the same call the recompute pass makes. */
        val decision: AccountRules.Decision,
        val overrides: Map<String, Category>,
        val cardEvents: List<CardEvent>,
        /** Bank debit id → the card it pays ([AccountRules.cardPayments]). */
        val paysCard: Map<Long, String>,
        /** By the joined record's rawHash. */
        val mergeReasons: Map<String, MergeReason>,
        val aiHashes: Set<String>,
        val marks: List<Mark>,
        val statements: List<Reconcile.StatementMeta>,
        val openReviews: List<ReviewEntity>,
    )

    /** "Reconciled through [throughDay]". */
    data class Mark(val accountKey: String, val throughDay: Long)

    /** The lines for [s].txn, in the spec's order; only those that apply. */
    fun transaction(s: State, zone: ZoneId, now: Long): List<ExplainLine> {
        val t = s.txn
        val words = ExplainWords(zone, now)
        val byId = s.txns.associateBy { it.id }
        val views = s.txns.map { it.toView(s.book) }
        val peer = t.transferPeerId?.let { byId[it] }
        val bill = cardBill(s, peer, views)
        return sources(s, words) + mergeReasons(s, words) + counted(s, peer, bill) + category(s) + account(s) +
            links(s, peer, bill, byId, words) + recurring(s, zone, views) + reconciled(s, zone, words) + questions(s, byId, words)
    }

    // ---- where it came from ----

    private fun sources(s: State, words: ExplainWords): List<ExplainLine> {
        val out = s.records.map { r ->
            val (text, icon) = when (r.source) {
                Source.SMS -> when {
                    r.sender == PASTE_SENDER -> "Pasted message"
                    r.sender == UNKNOWN_SENDER || r.sender.isEmpty() -> "Bank SMS"
                    else -> "Bank SMS from ${ExplainWords.senderName(r.sender)}"
                } to ExplainLine.Icon.SMS
                // Bank alert emails are stored as notifications, sender "email:<domain or name>".
                Source.NOTIFICATION -> if (r.sender.startsWith(EmailParser.SENDER_PREFIX)) {
                    "Bank email from ${r.sender.removePrefix(EmailParser.SENDER_PREFIX)}" to ExplainLine.Icon.EMAIL
                } else "${ExplainWords.senderName(r.sender)} notification" to ExplainLine.Icon.NOTIFICATION
                Source.STATEMENT -> {
                    val bank = s.book.find(r.accountLast4)?.bank
                    (if (bank == null || bank == "Account") "Statement" else "$bank statement") + " (${r.sender})" to ExplainLine.Icon.STATEMENT
                }
                Source.ORDER -> "Order email from ${r.sender}" to ExplainLine.Icon.ORDER
                Source.MANUAL -> (if (r.sender == Reconcile.ADJUSTMENT_SENDER) "Added by you (reconciliation adjustment)" else "Added by you") to ExplainLine.Icon.MANUAL
            }
            ExplainLine(ExplainLine.Kind.SOURCE, "$text · ${words.dateTime(r.timestamp, r.toParsed().timeKnown)}", icon, ExplainLine.Action.Raw(r.id))
        }
        return if (s.records.none { it.rawHash in s.aiHashes }) out
        else out + ExplainLine(ExplainLine.Kind.SOURCE, "Read by on-device AI", ExplainLine.Icon.AI)
    }

    // ---- why these were combined ----

    /** One line per merge: the reason recorded at merge time, else the best the records still show. */
    private fun mergeReasons(s: State, words: ExplainWords): List<ExplainLine> {
        if (s.records.size < 2) return emptyList()
        val list = s.records.map { it.toParsed() }
        val texts = mutableListOf<String>()
        val unexplained = mutableListOf<ParsedRecord>()
        for (r in list) {
            val why = s.mergeReasons[r.rawHash]
            if (why == null) { unexplained += r; continue }
            val others = list.filter { it.rawHash != r.rawHash }
            val other = others.firstOrNull { it.rawHash == why.withHash }
            texts += when {
                other != null -> text(why.code, r, other, words)
                why.code == Matcher.MergeCode.CONFIRMED -> text(why.code, r, r, words)
                // The record that showed it was separated: claim only what the others still show.
                else -> recomputed(r, others, s.book, words)
            }
        }
        // n records need n − 1 reasons; merges from before reasons were kept are worked out again.
        var missing = s.records.size - 1 - texts.size
        for (r in unexplained.drop(1)) {
            if (missing <= 0) break
            missing--
            texts += recomputed(r, list.filter { it.rawHash != r.rawHash }, s.book, words)
        }
        return texts.distinct().map { ExplainLine(ExplainLine.Kind.MERGE_REASON, it, ExplainLine.Icon.MERGE) }
    }

    private fun recomputed(r: ParsedRecord, others: List<ParsedRecord>, book: AccountBook, words: ExplainWords): String {
        Matcher.usableRef(r)?.let { ref ->
            others.firstOrNull { it.ref?.let(Matcher::normRef) == ref }?.let { return text(Matcher.MergeCode.REF, r, it, words) }
        }
        fun sameAccount(o: ParsedRecord) = r.accountLast4 != null && o.accountLast4 != null && book.same(o.accountLast4, r.accountLast4)
        r.balancePaise?.let { b ->
            others.firstOrNull { it.balancePaise == b && sameAccount(it) }?.let { return text(Matcher.MergeCode.BALANCE, r, it, words) }
        }
        fun day(ts: Long) = Matcher.dayOf(ts, words.zone)
        val shared = mutableListOf("same amount")
        if (others.any { day(it.timestamp) == day(r.timestamp) }) shared += "day"
        if (others.any(::sameAccount)) shared += "account"
        return "$COMBINED_EARLIER (${joined(shared)})"
    }

    /** "same amount, day and account". */
    private fun joined(parts: List<String>) = if (parts.size < 2) parts.joinToString("") else parts.dropLast(1).joinToString(", ") + " and " + parts.last()

    private fun text(code: Matcher.MergeCode, r: ParsedRecord, o: ParsedRecord, words: ExplainWords): String {
        val sameDay = Matcher.dayOf(r.timestamp, words.zone) == Matcher.dayOf(o.timestamp, words.zone)
        val names = listOfNotNull(o.counterparty, r.counterparty).map(Categorizer::displayName)
        val pair = if (names.size == 2 && !names[0].equals(names[1], ignoreCase = true)) names else names.take(1)
        val whenText = if (sameDay) "Same day" else "Close in time"
        return when (code) {
            Matcher.MergeCode.REF -> {
                // The other record's first: the proof may have come from a record that moved with [r].
                val ref = Matcher.usableRef(o) ?: Matcher.usableRef(r) ?: ""
                val upi = RefFamily.of(ref) == RefFamily.RRN && (r.channel == Channel.UPI || o.channel == Channel.UPI)
                "Same ${if (upi) "UPI reference" else "reference"} $ref"
            }
            Matcher.MergeCode.BALANCE -> "Same balance after payment" + ((o.balancePaise ?: r.balancePaise)?.let { " (${Amounts.format(it)})" } ?: "")
            Matcher.MergeCode.BALANCE_CHAIN -> "The account balance moved only once, so this is one payment"
            Matcher.MergeCode.MERCHANT -> "$whenText, amount and merchant" + if (pair.isEmpty()) "" else " (${pair.joinToString(" = ")})"
            Matcher.MergeCode.SIMILAR -> "$whenText, amount and a similar merchant name" + if (pair.isEmpty()) "" else " (${pair.joinToString(" ≈ ")})"
            Matcher.MergeCode.TIME -> {
                val account = r.accountLast4 != null && o.accountLast4 != null
                if (r.timeKnown && o.timeKnown) "Same amount${if (account) " and account" else ""}, ${ExplainWords.gap(r.timestamp - o.timestamp)} apart"
                else "Same ${joined(listOfNotNull("day".takeIf { sameDay }, "amount", "account".takeIf { account }))}"
            }
            Matcher.MergeCode.CONFIRMED -> "You confirmed same payment"
        }
    }

    // ---- how it's counted ----

    /** The card a card-bill payment paid, and the statement it went to when one is on record. */
    private data class CardBill(val card: Account?, val statement: CardEvent?, val issuer: String?)

    private fun cardBill(s: State, peer: TxnEntity?, views: List<TxnView>): CardBill? {
        val t = s.txn
        if (t.category != Category.CARD_BILL) return null
        val book = s.book
        val known = listOfNotNull(s.decision.target, peer?.let { book.root(it.accountLast4) }, book.root(t.accountLast4))
            .firstOrNull { it.type == AccountType.CREDIT_CARD }
        val ids = listOfNotNull(t.id, peer?.id).toSet()
        val paysCard = Cards.whichCard(s.cardEvents, views, s.paysCard)
        for ((last4, events) in s.cardEvents.filter { it.timestamp < t.timestamp }.groupBy { it.cardLast4 }.toSortedMap()) {
            if (known != null && !book.same(known.last4, last4)) continue
            val statement = Cards.latestStatement(events) ?: continue
            val issuer = events.maxBy { it.timestamp }.issuer
            if (Cards.paymentsSince(last4, issuer, statement.timestamp, views, paysCard).none { it.id in ids }) continue
            return CardBill(known ?: book.find(last4), statement, issuer)
        }
        return CardBill(known, null, null)
    }

    private fun counted(s: State, peer: TxnEntity?, bill: CardBill?): ExplainLine {
        val t = s.txn
        val book = s.book
        val counting = t.toView(book).counting
        val text = when (counting) {
            TxnView.Counting.Spending -> "Counted as spending in ${t.category.label}"
            TxnView.Counting.Income -> "Counted as income"
            TxnView.Counting.Refund -> "Refund: reduces spending"
            TxnView.Counting.Failed -> "Not counted: failed or reversed"
            TxnView.Counting.NotMine -> "Not counted: account marked not mine" + (book.root(t.accountLast4)?.let { " (${it.shortName})" } ?: "")
            TxnView.Counting.Excluded -> "Not counted: you excluded it"
            is TxnView.Counting.Outside -> when (counting.category) {
                Category.TRANSFER -> {
                    val own = book.root(t.accountLast4)
                    val other = peer?.let { book.root(it.accountLast4) } ?: s.decision.target
                    val path = if (own != null && other != null && own.key != other.key) {
                        val (from, to) = if (t.direction == Direction.DEBIT) own to other else other to own
                        " (${from.plainName} → ${to.plainName})"
                    } else ""
                    "Not counted: transfer between your accounts$path"
                }
                Category.CARD_BILL -> "Not counted: credit card bill payment" + (bill?.card?.let { " for ${it.plainName}" } ?: "")
                Category.WALLET -> "Not counted: wallet top-up"
                // Not in the spec's list: a category picked by hand that no total takes.
                else -> "Not counted: money ${if (t.direction == Direction.CREDIT) "in" else "out"} marked as ${counting.category.label}"
            }
        }
        val icon = when (counting) {
            TxnView.Counting.Spending, TxnView.Counting.Income, TxnView.Counting.Refund -> ExplainLine.Icon.COUNTED
            else -> ExplainLine.Icon.NOT_COUNTED
        }
        return ExplainLine(ExplainLine.Kind.COUNTED, text, icon)
    }

    // ---- category ----

    private fun category(s: State): ExplainLine {
        val t = s.txn
        val label = t.category.label
        val name = Categorizer.displayName(t.counterparty)
        val other = s.decision.target?.plainName
        val why: String? = if (t.categoryLocked) {
            if (t.counterparty != null && s.overrides[Categorizer.overrideKey(t.counterparty, t.direction)] == t.category) ", because you set all $name payments to $label"
            else ", because you set it"
        } else if (s.decision.category != t.category) {
            // Set by something the rules don't re-derive (a restored or older row): no claim.
            null
        } else when (val w = s.decision.why) {
            is AccountRules.Why.ByCategorizer -> when (w.why) {
                Categorizer.Why.RULE -> ", from merchant $name"
                Categorizer.Why.OVERRIDE -> ", because you set all $name payments to $label"
                Categorizer.Why.CREDIT -> ", because money came in"
                Categorizer.Why.NO_NAME -> ", no merchant name to go by"
                Categorizer.Why.PERSON -> ", because $name looks like a person"
                Categorizer.Why.UNKNOWN -> ", no rule matched $name"
                Categorizer.Why.KIND -> ", because the message says ${t.kind.label.lowercase(Locale.US)}"
                Categorizer.Why.TRANSFER -> null
            }
            AccountRules.Why.Offset -> ", because it offsets an earlier payment"
            AccountRules.Why.Linked -> ", because it pairs with an entry on ${other ?: "your other account"}"
            AccountRules.Why.NamedAccount -> ", because the message names ${other?.let { "your $it" } ?: "your account"}"
            AccountRules.Why.SelfName -> ", because it names you (your name or UPI ID)"
            AccountRules.Why.ByAccountType -> ", because of the account's type"
            AccountRules.Why.CardBillWords -> ", because the payee is a credit card bill"
            AccountRules.Why.MealCard -> " (meal card spend)"
        }
        return ExplainLine(ExplainLine.Kind.CATEGORY, label + (why ?: ""), ExplainLine.Icon.CATEGORY, ExplainLine.Action.ChangeCategory)
    }

    // ---- account ----

    private fun account(s: State): List<ExplainLine> {
        val a = s.book.find(s.txn.accountLast4) ?: return emptyList()
        val root = s.book.root(s.txn.accountLast4)
        val text = a.fullName + if (root != null && root.key != a.key) ", linked debit card of ${root.shortName}" else ""
        val icon = when {
            a.type == AccountType.CREDIT_CARD || a.type == AccountType.DEBIT_CARD -> ExplainLine.Icon.CARD
            a.type.isWalletLike -> ExplainLine.Icon.WALLET
            else -> ExplainLine.Icon.ACCOUNT
        }
        return listOf(ExplainLine(ExplainLine.Kind.ACCOUNT, text, icon, ExplainLine.Action.OpenAccount(a.key)))
    }

    // ---- links ----

    private fun links(s: State, peer: TxnEntity?, bill: CardBill?, byId: Map<Long, TxnEntity>, words: ExplainWords): List<ExplainLine> {
        val t = s.txn
        val out = mutableListOf<ExplainLine>()
        fun add(text: String, id: Long?) {
            out += ExplainLine(ExplainLine.Kind.LINK, text, ExplainLine.Icon.LINK, id?.let(ExplainLine.Action::OpenTxn))
        }
        fun refundWord(x: TxnEntity) = if (x.kind == Kind.REVERSAL) "Reversal" else "Refund"
        t.offsetOfId?.let { byId[it] }?.let { add("${refundWord(t)} of ${ExplainWords.money(it)} on ${words.date(it.timestamp)}", it.id) }
        for (r in s.txns.filter { it.offsetOfId == t.id }.sortedBy { it.timestamp }) {
            add("${if (r.kind == Kind.REVERSAL) "Reversed" else "Refunded"}: ${Amounts.format(r.amountPaise)} on ${words.date(r.timestamp)}", r.id)
        }
        val statement = bill?.statement
        // The card's own "payment received" names no statement to pay toward from the other side.
        if (statement != null && (t.direction == Direction.DEBIT || peer == null)) {
            add("Paid toward ${bill.card?.bank ?: bill.issuer} card statement of ${words.date(statement.timestamp)}", peer?.id)
        } else if (peer != null) {
            val account = s.book.root(peer.accountLast4)?.plainName
            val side = if (peer.direction == Direction.CREDIT) "credit" else "debit"
            add((if (t.category == Category.CARD_BILL) "Linked card bill payment: " else "Linked transfer: ") + side + (account?.let { " on $it" } ?: ""), peer.id)
        }
        return out
    }

    // ---- recurring ----

    private fun recurring(s: State, zone: ZoneId, views: List<TxnView>): List<ExplainLine> {
        val insights = Insights(zone)
        val r = insights.recurring(views).firstOrNull { s.txn.id in it.ids } ?: return emptyList()
        val every = when (r.intervalDays) { 7 -> "weekly"; 14 -> "fortnightly"; 30 -> "monthly"; 91 -> "quarterly"; else -> "yearly" }
        val drill = insights.recurringDrill(views, listOf(r), TxnFilter(title = r.merchant, subtitle = "The regular payments"))
        return listOf(ExplainLine(ExplainLine.Kind.RECURRING, "Part of a $every pattern: ${r.merchant} about ${Amounts.format(r.typicalPaise)}, ${r.occurrences} times",
            ExplainLine.Icon.RECURRING, ExplainLine.Action.Drill(drill)))
    }

    // ---- reconciled ----

    private fun reconciled(s: State, zone: ZoneId, words: ExplainWords): List<ExplainLine> {
        val last4 = s.txn.accountLast4 ?: return emptyList()
        val day = Matcher.dayOf(s.txn.timestamp, zone)
        fun covers(key: String): Boolean {
            val scope = s.book.byKey(key)?.let { Reconcile.Scope.of(it, s.book) }
                ?: key.removePrefix("acct:").let { Reconcile.Scope(key, it, it, setOf(it)) }
            return scope.has(last4)
        }
        val mark = s.marks.filter { it.throughDay >= day && covers(it.accountKey) }
            .sortedWith(compareByDescending<Mark> { it.throughDay }.thenBy { it.accountKey }).firstOrNull() ?: return emptyList()
        val statement = s.statements.any { it.accountKey == mark.accountKey && (day in it.fromDay..it.toDay || it.toDay == mark.throughDay) }
        val bank = s.book.find(mark.accountKey.removePrefix("acct:"))?.bank
        val with = if (statement) " with ${bank?.takeIf { it != "Account" }?.let { "$it " } ?: ""}statement" else ""
        return listOf(ExplainLine(ExplainLine.Kind.RECONCILED, "Reconciled$with through ${words.epochDay(mark.throughDay)}",
            ExplainLine.Icon.RECONCILED, ExplainLine.Action.OpenAccount(mark.accountKey)))
    }

    // ---- open questions ----

    private fun questions(s: State, byId: Map<Long, TxnEntity>, words: ExplainWords): List<ExplainLine> {
        val t = s.txn
        return s.openReviews.sortedBy { it.id }.mapNotNull { rv ->
            if (rv.txnId != t.id && rv.otherTxnId != t.id) return@mapNotNull null
            val o = byId[if (rv.txnId == t.id) rv.otherTxnId else rv.txnId] ?: return@mapNotNull null
            val sameDay = Matcher.dayOf(o.timestamp, words.zone) == Matcher.dayOf(t.timestamp, words.zone)
            val at = if (sameDay && o.timeKnown) "at ${words.time(o.timestamp)}" else "on ${words.date(o.timestamp)}"
            val text = if (rv.asTransfer) "Possibly a transfer between your accounts, with ${ExplainWords.money(o)} $at"
                else "Possible duplicate of ${ExplainWords.money(o)} $at"
            ExplainLine(ExplainLine.Kind.QUESTION, text, ExplainLine.Icon.QUESTION, ExplainLine.Action.Review(rv.id))
        }
    }

    // ---- check one transaction for duplicates (spec section 2) ----

    /** The words for why [other] isn't the same payment as [t]. */
    fun ruledOutText(why: List<Matcher.RuledOut>, t: TxnEntity, other: TxnEntity, words: ExplainWords): String {
        val sameDay = Matcher.dayOf(t.timestamp, words.zone) == Matcher.dayOf(other.timestamp, words.zone)
        val apart = if (sameDay) "${ExplainWords.gap(t.timestamp - other.timestamp)} apart" else "different day"
        val parts = mutableListOf<String>()
        for (w in why) {
            val p = when (w) {
                Matcher.RuledOut.DAYS, Matcher.RuledOut.FAR_APART, Matcher.RuledOut.ORDER_WINDOW -> apart
                Matcher.RuledOut.BALANCE_TWO -> "the balance shows two payments"
                Matcher.RuledOut.REFERENCE -> "different reference numbers"
                Matcher.RuledOut.ACCOUNT -> "different accounts"
                // Says little next to a sharper reason ("different day and the balance …").
                Matcher.RuledOut.SAME_FEED -> if (why.size > 1) continue else "two separate messages of the same kind"
                Matcher.RuledOut.SAID_DIFFERENT -> "you said these are different payments"
                Matcher.RuledOut.ANSWERED -> "you already kept these separate"
                Matcher.RuledOut.DIFFERENT_MERCHANT -> "different merchant names"
                Matcher.RuledOut.NOT_ENOUGH -> if (sameDay) "nothing besides the amount matches" else apart
                Matcher.RuledOut.LINKED -> "they are already linked (a transfer or a refund)"
                Matcher.RuledOut.ADJUSTMENT -> "one is a reconciliation adjustment"
                Matcher.RuledOut.FAILED -> "one of them failed"
                Matcher.RuledOut.AMOUNT -> "different amounts"
                Matcher.RuledOut.DIRECTION -> "one is money in, the other money out"
            }
            if (p !in parts) parts += p
        }
        return "${ExplainWords.money(other)} on ${words.date(other.timestamp)}: ${parts.joinToString(" and ")}"
    }

    /** What speaks for and against one payment. [a] is the older transaction. */
    fun evidence(a: Matcher.Candidate, b: Matcher.Candidate, proven: Boolean, book: AccountBook, e: DuplicateEvidence, zone: ZoneId): Pair<List<String>, List<String>> {
        val pro = mutableListOf("Same amount")
        val con = mutableListOf<String>()
        a.refs.intersect(b.refs).sorted().firstOrNull()?.let { pro += "Same reference $it" }
        if (proven) pro += "The balance shows one payment"
        else if (b.records.any { Matcher.balanceVerdict(it, a, book, e).first == BalanceVerdict.SAME }) pro += "The balance moved only once"
        if (a.accounts.isNotEmpty() && b.accounts.isNotEmpty()) pro += "Same account" else con += "One of them names no account"
        val gap = abs(a.timestamp - b.timestamp)
        val apart = "${ExplainWords.gap(gap).replaceFirstChar { it.uppercase() }} apart"
        val timed = a.records.any { it.timeKnown } && b.records.any { it.timeKnown }
        when {
            Matcher.dayOf(a.timestamp, zone) != Matcher.dayOf(b.timestamp, zone) -> con += "Different day"
            !timed -> pro += "Same day"
            gap <= Matcher.LIVE_WINDOW_MS -> pro += apart
            else -> con += apart
        }
        val x = a.records.firstNotNullOfOrNull { it.counterparty }
        val y = b.records.firstNotNullOfOrNull { it.counterparty }
        if (x != null && y != null) {
            val similarity = b.records.maxOf { Matcher.nameSimilarity(it, a, e) }
            val pair = "${Categorizer.displayName(x)}, ${Categorizer.displayName(y)}"
            when {
                similarity >= 0.8 -> pro += "Same merchant ($pair)"
                similarity >= 0.5 -> pro += "Similar merchant names ($pair)"
                else -> con += "Different merchant names ($pair)"
            }
        }
        return pro to con
    }
}

/** What "Check for duplicates" found for one transaction. */
data class DuplicateCheck(
    val suspects: List<Suspect> = emptyList(),
    /** Candidates that aren't the same payment, closest in time first. */
    val ruledOut: List<RuledOut> = emptyList(),
) {
    data class Suspect(
        val otherId: Long,
        /** The balances show one payment. */
        val proven: Boolean,
        val evidenceFor: List<String>,
        val evidenceAgainst: List<String>,
        /** The open question about this pair, if there is one. */
        val reviewId: Long? = null,
    )

    /** [text]: "₹450 Swiggy on 23 Dec: different day and the balance shows two payments". */
    data class RuledOut(val otherId: Long, val text: String)

    companion object {
        const val NONE = "No duplicates found"
        /** Nothing else of this amount nearby. */
        const val NO_CANDIDATES = "No other payment of this amount within 3 days."
    }
}

// ---- plain-language summary (spec section 3) ----

object ExplainSummary {
    private const val NUM = """(\d{1,3}(?:,\d{2,3})+(?:\.\d{1,2})?|\d+(?:\.\d{1,2})?)"""
    private val NUMBER = Regex("""\d+(?:,\d+)*(?:\.\d+)?""")
    private val MONEY_AFTER = Regex("""$NUM\s*(?:rupees?|rs\b|inr|₹)""", RegexOption.IGNORE_CASE)
    private val SCALE = Regex("""\b(?:hundred|thousand|lakhs?|crores?|million)\b""", RegexOption.IGNORE_CASE)
    private val SPELLED = Regex("""\b[a-z]+[\s-]+rupees?\b""", RegexOption.IGNORE_CASE)
    private val SPACES = Regex("""\s+""")

    private fun value(s: String) = Amounts.toPaise(s.replace(",", ""))

    /** Numbers written as money ("₹450", "Rs. 450", "450 rupees"), in paise. */
    private fun money(text: String): Set<Long> =
        (Amounts.CURRENCY_AMOUNT.findAll(text) + MONEY_AFTER.findAll(text)).mapNotNull { value(it.groupValues[1]) }.toSet()

    /** The model's text, or null when it says an amount (or any number) the lines don't. */
    fun validate(summary: String?, lines: List<String>): String? {
        val s = summary?.replace(SPACES, " ")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val source = lines.joinToString("\n")
        if (!money(source).containsAll(money(s))) return null
        // A bare number must be in the lines too ("about 650" when the lines say ₹649).
        fun numbers(t: String) = NUMBER.findAll(t).mapNotNull { value(it.value) }.toSet()
        if (!numbers(source).containsAll(numbers(s))) return null
        // "five hundred rupees", "2 lakh".
        fun words(r: Regex, t: String) = r.findAll(t).map { it.value.lowercase(Locale.US) }.toSet()
        if (!words(SCALE, source).containsAll(words(SCALE, s))) return null
        // "fifty rupees": an amount spelled out. Before "rupees" only a number is checked above.
        if (!words(SPELLED, source).containsAll(words(SPELLED, s))) return null
        return s
    }

    /** Asks the model about the line texts only. Null when unavailable, failed or not trustworthy. */
    suspend fun make(lines: List<ExplainLine>, reader: MessageReader): String? {
        if (lines.isEmpty() || !reader.isAvailable()) return null
        val texts = lines.map { it.text }
        val out = try {
            reader.summarize(texts)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Throwable) {
            null // The error may quote the prompt: nothing is logged.
        }
        return validate(out, texts)
    }

    /** The instruction given to the model; the line texts go after it, and nothing else. */
    val INSTRUCTIONS = """
        You get facts about one transaction in a money app. Say in one or two short, plain sentences how the app treats it and why. Use only these facts. Copy amounts, dates and names exactly; never add, compute or round a number.
    """.trimIndent()

    fun prompt(lines: List<String>) = INSTRUCTIONS + "\n" + lines.joinToString("\n") { "- $it" }
}
