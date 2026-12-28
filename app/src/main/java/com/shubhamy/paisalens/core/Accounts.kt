package com.shubhamy.paisalens.core

import java.time.Instant
import java.time.ZoneId
import kotlin.math.abs

/** What an account is. Stored by name in `accounts.type` and in backups (same names on iOS). */
enum class AccountType(val label: String) {
    SAVINGS("Savings"), CURRENT("Current"), CREDIT_CARD("Credit card"), DEBIT_CARD("Debit card"),
    WALLET("Wallet"), MEAL_CARD("Meal card"), LOAN("Loan"), OTHER("Other");

    /** Wallets and meal cards: listed apart from bank accounts. */
    val isWalletLike get() = this == WALLET || this == MEAL_CARD

    companion object {
        fun of(name: String?): AccountType? = entries.firstOrNull { it.name == name }
    }
}

/** What the user saved about one account (a row of the `accounts` table). Only edited or added accounts are stored. */
data class AccountSetting(
    val key: String,
    val last4: String,
    val bank: String?,
    /** Null = use the auto-guessed type. */
    val type: AccountType?,
    val nickname: String?,
    val mine: Boolean = true,
    /** Key of the account a debit card draws from. */
    val linkedTo: String? = null,
    val manual: Boolean = false,
    val createdAt: Long = 0,
) {
    companion object {
        const val MAX_NICKNAME = 30
        fun keyOf(last4: String) = "acct:$last4"
    }
}

enum class SelfIdKind { NAME, VPA }

/** One of the user's own names as banks print them, or one of their UPI IDs. */
data class SelfId(val value: String, val kind: SelfIdKind, val createdAt: Long = 0) {
    companion object {
        /** Trimmed; names upper-cased, VPAs lower-cased (same as iOS). Null when blank. */
        fun normalize(value: String, kind: SelfIdKind): String? {
            val v = value.trim().replace(Regex("""\s+"""), " ")
            if (v.isEmpty()) return null
            return if (kind == SelfIdKind.NAME) v.uppercase() else v.lowercase()
        }
        fun kindOf(value: String) = if ('@' in value) SelfIdKind.VPA else SelfIdKind.NAME
    }
}

/** How often an account appears for one sender (records grouped by account, sender, source). */
data class AccountUsage(val last4: String, val sender: String, val source: Source, val n: Int, val lastSeen: Long,
                        val debitCardHits: Int = 0, val creditCardHits: Int = 0)

/** An account as the app shows and counts it: auto-detected data merged with the user's edits. */
data class Account(
    val key: String,
    val last4: String,
    val bank: String?,
    val type: AccountType,
    /** What the app would guess without the user's choice. */
    val guessedType: AccountType,
    val nickname: String?,
    val mine: Boolean,
    val linkedTo: String?,
    val manual: Boolean,
    /** True when the user edited or added it (a row in `accounts`). */
    val stored: Boolean,
    val txnCount: Int = 0,
    val lastSeen: Long? = null,
    val createdAt: Long = 0,
) {
    val plainName get() = "${bank ?: "Account"} ••$last4"
    /** Tight rows: the nickname alone, else "HDFC ••1234". */
    val shortName get() = nickname ?: plainName
    /** Detail screens: "Salary account (HDFC ••1234)". */
    val fullName get() = nickname?.let { "$it ($plainName)" } ?: plainName

    fun toSetting() = AccountSetting(key, last4, bank, type, nickname, mine, linkedTo, manual, createdAt)

    /** The group on the My accounts screen. */
    val group: AccountGroup get() = when {
        !mine -> AccountGroup.NOT_MINE
        type == AccountType.CREDIT_CARD -> AccountGroup.CREDIT_CARDS
        type == AccountType.DEBIT_CARD -> AccountGroup.DEBIT_CARDS
        type.isWalletLike -> AccountGroup.WALLETS
        type == AccountType.LOAN -> AccountGroup.LOANS
        else -> AccountGroup.BANK
    }
}

enum class AccountGroup(val label: String) {
    BANK("Bank accounts"), CREDIT_CARDS("Credit cards"), DEBIT_CARDS("Debit cards"), WALLETS("Wallets & meal cards"), LOANS("Loans"), NOT_MINE("Not mine")
}

/** Builds the account list from what the app already has. Mirrored on iOS. */
object AccountDetect {
    /**
     * One account per last4 seen on records, card events (credit cards) or meal-card wallets. The
     * bank comes from the SMS sender mapping ([Banks]); the same last4 at two banks keeps one row
     * with the most frequent bank (rare; documented in the spec).
     */
    fun detect(usage: List<AccountUsage>, txnCounts: Map<String, Pair<Int, Long>>, cardEvents: List<CardEvent>): List<Account> {
        val cards = cardEvents.groupBy { it.cardLast4 }
        val keys = (usage.map { it.last4 } + cards.keys + txnCounts.keys).toSortedSet()
        val byLast4 = usage.groupBy { it.last4 }
        return keys.map { last4 ->
            val rows = byLast4[last4].orEmpty()
            val bank = rows.filter { it.source == Source.SMS }.groupBy { Banks.name(it.sender) }.mapValues { (_, l) -> l.sumOf { it.n } }
                .maxWithOrNull(compareBy<Map.Entry<String, Int>> { it.value }.thenBy { it.key })?.key
                ?: cards[last4]?.maxByOrNull { it.timestamp }?.issuer
            val type = guessType(bank, cards.containsKey(last4), rows.sumOf { it.debitCardHits }, rows.sumOf { it.creditCardHits })
            val (n, last) = txnCounts[last4] ?: (0 to (rows.maxOfOrNull { it.lastSeen } ?: cards[last4]?.maxOf { it.timestamp }))
            Account(AccountSetting.keyOf(last4), last4, bank, type, type, null, mine = true, linkedTo = null, manual = false, stored = false,
                txnCount = n, lastSeen = last)
        }
    }

    /** Card events → credit card; Pluxee / Sodexo / Zeta → meal card; "debit card" / "card used" SMS → debit card; else savings. */
    fun guessType(bank: String?, hasCardEvents: Boolean, debitCardHits: Int, creditCardHits: Int): AccountType = when {
        hasCardEvents -> AccountType.CREDIT_CARD
        bank != null && (Banks.isMealCard(bank) || Regex("""pluxee|sodexo|meal""", RegexOption.IGNORE_CASE).containsMatchIn(bank)) -> AccountType.MEAL_CARD
        creditCardHits > debitCardHits -> AccountType.CREDIT_CARD
        debitCardHits > 0 -> AccountType.DEBIT_CARD
        else -> AccountType.SAVINGS
    }
}

/**
 * The user's accounts and own names / UPI IDs, consulted by the matcher, the categoriser and the
 * summaries. Pure; built from stored rows + self IDs + auto-detected accounts. Mirrored on iOS.
 *
 * An account is MINE unless the user marked it "Not mine" (the spec's default), so any account
 * the app has seen counts as the user's own. "Unknown" means no account number at all.
 */
class AccountBook(val accounts: List<Account>, val selfIds: List<SelfId> = emptyList(), val enabled: Boolean = true) {
    private val byLast4 = accounts.associateBy { it.last4 }
    private val byTail = accounts.groupBy { it.last4.takeLast(4) }.mapValues { (_, l) -> l.first() }
    private val byKey = accounts.associateBy { it.key }

    fun find(last4: String?): Account? {
        if (last4.isNullOrBlank()) return null
        return byLast4[last4] ?: byTail[last4.takeLast(4)] ?: accounts.firstOrNull { Matcher.sameAccount(it.last4, last4) }
    }

    fun byKey(key: String?): Account? = key?.let { byKey[it] }

    /** Marked "Not mine", or a card linked to a not-mine account. */
    fun isNotMine(last4: String?): Boolean = find(last4)?.mine == false || root(last4)?.mine == false
    /** Any account number not marked "Not mine". */
    fun isMine(last4: String?): Boolean = !last4.isNullOrBlank() && !isNotMine(last4)
    fun type(last4: String?): AccountType? = find(last4)?.type

    /** The account a linked debit card draws from (followed up to a few hops), else the account itself. */
    fun root(last4: String?): Account? {
        var a = find(last4) ?: return null
        repeat(4) { a = byKey[a.linkedTo ?: return a]?.takeIf { it.key != a.key } ?: return a }
        return a
    }

    /** The account number the money counts under; a link to an account the app hasn't seen yet still resolves to its number. */
    fun rootLast4(last4: String?): String? {
        if (last4 == null) return null
        val r = root(last4) ?: return last4
        return if (r.linkedTo != null && byKey[r.linkedTo] == null) r.linkedTo.removePrefix("acct:") else r.last4
    }

    /** Same account: same number, or a linked debit card and its account. */
    fun same(a: String, b: String): Boolean {
        if (Matcher.sameAccount(a, b)) return true
        val ra = rootLast4(a) ?: return false
        val rb = rootLast4(b) ?: return false
        return Matcher.sameAccount(ra, rb)
    }

    fun shortName(last4: String): String = find(last4)?.shortName ?: "A/c ••$last4"
    fun fullName(last4: String): String = find(last4)?.fullName ?: "A/c ••$last4"
    /** The name of the account the money counts under (a linked card's parent). */
    fun rootName(last4: String): String = root(last4)?.shortName ?: shortName(last4)

    val mineCreditCards: List<Account> get() = accounts.filter { it.mine && it.type == AccountType.CREDIT_CARD }
    private val hasMineLoan = accounts.any { it.mine && it.type == AccountType.LOAN }

    /** A counterparty that is one of the user's own names (similarity ≥ 0.8, names only), or one of their UPI IDs (exact, also in the narration). */
    fun isSelf(counterparties: Collection<String>, narration: String = ""): Boolean {
        if (selfIds.isEmpty()) return false
        val lowerNarr = narration.lowercase()
        return selfIds.any { id ->
            when (id.kind) {
                SelfIdKind.VPA -> counterparties.any { it.trim().lowercase() == id.value } ||
                    Regex("""(?<![\w.\-])${Regex.escape(id.value)}(?![\w\-])""").containsMatchIn(lowerNarr)
                // Names against names only: a VPA's handle ("shubham@ybl") could be anyone called Shubham.
                SelfIdKind.NAME -> counterparties.any { '@' !in it && nameMatches(it, id.value) }
            }
        }
    }

    /**
     * Similarity.merchant ≥ 0.8, except that one name inside the other only counts at a word
     * boundary: "S YADAV" is in "SHUBHAM S YADAV" but not in "VIKAS YADAV"; "A SHARMA" not in "NEHA SHARMA".
     */
    fun nameMatches(counterparty: String, self: String): Boolean {
        fun words(x: String) = x.uppercase().replace(Regex("""[^A-Z]+"""), " ").trim()
        val a = words(counterparty); val b = words(self)
        if (a.isEmpty() || b.isEmpty()) return false
        if (a == b) return true
        val (short, long) = if (a.length <= b.length) a to b else b to a
        if (Regex("""(?<![A-Z])${Regex.escape(short)}(?![A-Z])""").containsMatchIn(long)) return true
        val ka = Similarity.key(counterparty); val kb = Similarity.key(self)
        if (ka.contains(kb) || kb.contains(ka)) return false // inside, but not at a word boundary
        return Similarity.merchant(counterparty, self) >= 0.8
    }

    /**
     * One of the user's other MINE accounts named as where money went ("TRANSFER TO XXXX9876", or a
     * masked number inside a counterparty); never the row's own account.
     */
    fun namedAccount(narration: String, ownLast4: String?, counterparties: List<String> = emptyList()): Account? =
        (counterparties.asSequence().flatMap { namedAccounts(it, ownLast4, isCounterparty = true) } + namedAccounts(narration, ownLast4)).firstOrNull()

    /**
     * Every such account in [text], in the order named. In a narration (not [isCounterparty]) a number
     * only counts in transfer context ([inTransferContext]): elsewhere it says which account the row is on.
     */
    fun namedAccounts(text: String, ownLast4: String?, isCounterparty: Boolean = false): Sequence<Account> {
        if (text.isBlank()) return emptySequence()
        return MASKED.findAll(text).mapNotNull { m ->
            val a = mineEndingIn(m.groupValues[1]) ?: return@mapNotNull null
            if (!isCounterparty && !inTransferContext(text, m.range)) return@mapNotNull null
            // "from A/c XX1234 via Debit Card XX9999": a card is how money left, not where it went.
            a.takeUnless { ownLast4 != null && same(it.last4, ownLast4) || it.type == AccountType.DEBIT_CARD }
        }
    }

    /**
     * The closest cue in the 25 characters before [at] (same line) is to / trf / tfr / transfer / self /
     * imps / neft / rtgs, not "by" or "from"; and the number is not a cell of its own (an "Account" column).
     */
    private fun inTransferContext(text: String, at: IntRange): Boolean {
        val before = text.substring(0, at.first).substringAfterLast('\n')
        val after = text.substring(at.last + 1).substringBefore('\n')
        if (CELL_START.containsMatchIn(before) && CELL_END.containsMatchIn(after)) return false
        val cue = CUE.findAll(before.takeLast(25)).lastOrNull()?.value?.lowercase() ?: return false
        return cue != "by" && cue != "from"
    }

    /** [text] names any account of the user's ("XX2459"). */
    fun namesMine(text: String): Boolean = MASKED.findAll(text).any { mineEndingIn(it.groupValues[1]) != null }

    private fun mineEndingIn(digits: String): Account? = find(digits)?.takeIf { it.mine && Matcher.sameAccount(it.last4, digits) }

    internal fun hasLoan() = hasMineLoan

    companion object {
        /** No account knowledge: the matcher and categoriser behave as before accounts existed. */
        val EMPTY = AccountBook(emptyList(), emptyList(), enabled = false)

        private val CUE = Regex("""(?i)(?<![a-z])(?:to|trf|tfr|transfer|self|imps|neft|rtgs|by|from)(?![a-z])""")
        private val CELL_START = Regex("""(?:^|[,\t|;])[\s"]*$""")
        private val CELL_END = Regex("""^[\s"]*(?:$|[,\t|;])""")

        /** Masked account numbers only (helpline numbers, years and "BLOCK 4002" don't match). */
        private val MASKED = Regex(
            """(?i)(?:[x*•]{2,}[\s-]?|\b(?:a/?c|acct|account)\s*(?:no\.?|number)?\s*[:\-]?\s*[x*•]*\s?|\bending\s+(?:with\s+|in\s+)?[x*•]*)(\d{3,6})\b""")

        fun build(stored: List<AccountSetting>, selfIds: List<SelfId>, detected: List<Account>): AccountBook {
            val byKey = LinkedHashMap<String, Account>()
            detected.forEach { byKey[it.key] = it }
            for (s in stored) {
                // A stored row for "acct:123456" also covers records that only show "3456".
                val d = byKey[s.key] ?: detected.firstOrNull { Matcher.sameAccount(it.last4, s.last4) && it.last4.length != s.last4.length }
                if (d != null && d.key != s.key) byKey.remove(d.key)
                byKey[s.key] = Account(
                    key = s.key, last4 = s.last4, bank = s.bank ?: d?.bank, type = s.type ?: d?.guessedType ?: AccountType.SAVINGS,
                    guessedType = d?.guessedType ?: AccountType.SAVINGS, nickname = s.nickname?.trim()?.takeIf { it.isNotEmpty() }?.take(AccountSetting.MAX_NICKNAME),
                    mine = s.mine, linkedTo = s.linkedTo?.takeIf { it != s.key }, manual = s.manual, stored = true,
                    txnCount = d?.txnCount ?: 0, lastSeen = d?.lastSeen, createdAt = s.createdAt,
                )
            }
            return AccountBook(byKey.values.toList(), selfIds)
        }
    }
}

/**
 * Section 5 of the accounts spec: how account identity and type change how money is counted.
 * Pure; the repository stores the result (category, transfer links) so every summary keeps
 * working, and re-runs it over existing data when accounts or self IDs change.
 */
object AccountRules {
    private const val DAY = 86_400_000L
    /** Bump when a rule change must be applied to stored data. 1: account rules; 2: third-party evidence (5a). */
    const val VERSION = 2
    const val CARD_PAYMENT_WINDOW_MS = 3 * DAY
    private val NO_PAIR = setOf(Kind.FAILED, Kind.REFUND, Kind.REVERSAL, Kind.CASHBACK)
    private val CARD_GIVEBACK = Regex("""waiver|waived|reward|redemption|redeem|surcharge|merchant ?credit|chargeback|dispute|credit ?adj|cashback|refund""", RegexOption.IGNORE_CASE)
    private val CARD_BILL_TEXT = Regex("""\bcred\b|credit ?card|\bcc ?(?:bill|payment|pymt)|card ?bill""", RegexOption.IGNORE_CASE)
    private val EMI_TEXT = Regex("""\bemi\b|\bloan\b""", RegexOption.IGNORE_CASE)

    /** What the rules need to know about one transaction. */
    data class Facts(
        val direction: Direction,
        val kind: Kind,
        val accountLast4: String?,
        val counterparty: String?,
        /** Every name / VPA its records carry. */
        val counterparties: List<String> = listOfNotNull(counterparty),
        /** Raw texts (SMS body, statement row) joined, for "TRANSFER TO XXXX9876" and card-bill words. */
        val narration: String = "",
        val isOffset: Boolean = false,
        val hasPeer: Boolean = false,
        val peerLast4: String? = null,
        val channel: Channel = Channel.OTHER,
    )

    /** Why a category was chosen: the categorizer's answer, or what the accounts say. */
    sealed interface Why {
        data class ByCategorizer(val why: Categorizer.Why) : Why
        /** Linked to the payment it refunds / reverses. */
        data object Offset : Why
        /** A linked transfer. */
        data object Linked : Why
        /** Another of your accounts is named in it. */
        data object NamedAccount : Why
        /** One of your names / UPI IDs. */
        data object SelfName : Why
        /** The other account's (or its own account's) type decides: card, loan, wallet, meal card. */
        data object ByAccountType : Why
        data object CardBillWords : Why
        data object MealCard : Why
    }

    /** What the rules decided, why, and the other account of yours involved when they know it. */
    data class Decision(val category: Category, val why: Why, val target: Account? = null)

    /** The category a transaction gets automatically (the caller leaves user-locked categories alone). */
    fun category(f: Facts, book: AccountBook, overrides: Map<String, Category> = emptyMap()): Category = decide(f, book, overrides).category

    fun decide(f: Facts, book: AccountBook, overrides: Map<String, Category> = emptyMap()): Decision {
        fun categorized(isTransfer: Boolean = false, kind: Kind = f.kind): Decision {
            val (c, why) = Categorizer.explain(f.counterparty, f.direction, kind, isTransfer, overrides)
            return Decision(c, if (why == Categorizer.Why.TRANSFER) Why.Linked else Why.ByCategorizer(why))
        }
        if (f.isOffset) return Decision(Category.REFUND, Why.Offset)
        if (!book.enabled) return categorized(f.hasPeer)
        val ownMine = book.isMine(f.accountLast4) || f.accountLast4 == null
        val own = book.find(f.accountLast4)
        // A linked pair: what kind of move depends on the two accounts. A pair with a not-mine side is not a transfer.
        if (f.hasPeer && ownMine && (f.peerLast4 == null || book.isMine(f.peerLast4)))
            return Decision(pairCategory(f.direction, own?.type, book.type(f.peerLast4)), Why.Linked, book.root(f.peerLast4))
        val plain = categorized()
        val base = plain.category
        if (f.kind in NO_PAIR || !ownMine) return plain
        fun byType(c: Category) = Decision(c, Why.ByAccountType)
        when (own?.type) {
            // The card's own "payment received" is not income.
            // Waivers, reward redemptions and merchant credits are money back, not a payment.
            AccountType.CREDIT_CARD -> if (f.direction == Direction.CREDIT) {
                return byType(if (CARD_GIVEBACK.containsMatchIn(f.narration + " " + (f.counterparty ?: ""))) Category.REFUND else Category.CARD_BILL)
            }
            // EMI debits on a loan account are spending (EMI); its credit side is not income.
            AccountType.LOAN -> return byType(if (f.direction == Direction.DEBIT) Category.EMI else Category.TRANSFER)
            // Meal-card loads are an employer benefit, not income; spends are Food unless something better is known.
            AccountType.MEAL_CARD -> return if (f.direction == Direction.CREDIT) byType(Category.WALLET)
                else if (base == Category.OTHER || base == Category.PEOPLE || base == Category.WALLET) Decision(Category.FOOD, Why.MealCard) else plain
            // Money into a wallet is a top-up, not income; spends from it are spending.
            AccountType.WALLET -> if (f.direction == Direction.CREDIT) return byType(Category.WALLET)
                else if (base == Category.WALLET) return categorized(kind = Kind.PAYMENT)
            else -> {}
        }
        if (book.isSelf(f.counterparties, f.narration)) return Decision(Category.TRANSFER, Why.SelfName)
        book.namedAccount(f.narration, f.accountLast4, f.counterparties)?.let { target ->
            val c = when (target.type) {
                AccountType.CREDIT_CARD -> if (f.direction == Direction.DEBIT) Category.CARD_BILL else Category.TRANSFER
                AccountType.LOAN -> if (f.direction == Direction.DEBIT) Category.EMI else Category.TRANSFER
                AccountType.WALLET, AccountType.MEAL_CARD -> Category.WALLET
                else -> Category.TRANSFER
            }
            return Decision(c, Why.NamedAccount, target)
        }
        // A card purchase SMS names the card ("HDFC Bank Card 9999", "credit card"): never a bill payment by its wording.
        if (f.direction == Direction.DEBIT && own?.type != AccountType.CREDIT_CARD && !isCardPurchase(f)) {
            val text = (f.counterparties + f.narration).joinToString(" ")
            val cards = book.mineCreditCards
            if (cards.isNotEmpty() && base != Category.CARD_BILL) {
                if (CARD_BILL_TEXT.containsMatchIn(text)) return Decision(Category.CARD_BILL, Why.CardBillWords)
                if (cards.any { c -> issuerCard(c.bank)?.containsMatchIn(text) == true }) return Decision(Category.CARD_BILL, Why.CardBillWords)
            }
            // A "bill payment" that names a loan or EMI pays the user's loan, not a card.
            if (base == Category.CARD_BILL && book.hasLoan() && EMI_TEXT.containsMatchIn(text)) return byType(Category.EMI)
        }
        return plain
    }

    private val PURCHASE = Regex("""\bspent\b|\bpurchase|\bused (?:at|for)\b|\bpos\b""", RegexOption.IGNORE_CASE)
    private fun isCardPurchase(f: Facts) = f.channel == Channel.CARD || PURCHASE.containsMatchIn(f.narration)

    /** Both sides of a move between two of the user's accounts. */
    fun pairCategory(direction: Direction, own: AccountType?, peer: AccountType?): Category = when {
        own == AccountType.CREDIT_CARD || peer == AccountType.CREDIT_CARD -> Category.CARD_BILL
        own == AccountType.LOAN -> Category.TRANSFER
        peer == AccountType.LOAN -> if (direction == Direction.DEBIT) Category.EMI else Category.TRANSFER
        own?.isWalletLike == true || peer?.isWalletLike == true -> Category.WALLET
        else -> Category.TRANSFER
    }

    /** "SBI CARD", "HDFC Bank Credit Card", "ICICICARD". */
    private val issuerCache = java.util.concurrent.ConcurrentHashMap<String, Regex>()
    private fun issuerCard(bank: String?): Regex? {
        val w = bank?.substringBefore(' ')?.takeIf { it.length >= 2 } ?: return null
        return issuerCache.getOrPut(w) { issuerRegex(w) }
    }
    private fun issuerRegex(w: String): Regex {
        return Regex("""\b${Regex.escape(w)}\s*(?:bank\s*)?(?:credit\s*)?cards?\b""", RegexOption.IGNORE_CASE)
    }

    /** One side of a possible own-account transfer. */
    data class Side(val id: Long, val amountPaise: Long, val direction: Direction, val kind: Kind, val last4: String?, val timestamp: Long,
                    /** Statement rows only (no time of day). */
                    val statementOnly: Boolean,
                    /** Every name / VPA the transaction and its records carry. */
                    val counterparties: List<String> = emptyList(),
                    /** Each record's raw text. */
                    val narrations: List<String> = emptyList())

    /** What one side of a possible own-account transfer says about where the money went / came from. */
    enum class TransferEvidence { OWN_ACCOUNT, THIRD_PARTY, NONE }

    /** Words that alone name nobody (accounts spec 5a; same list on iOS). */
    private val GENERIC = Regex("""(?<![\p{L}])(?:a/c|upi|imps|neft|rtgs|transfer|trf|ft|to|from|by|self|own|account)(?![\p{L}])""", RegexOption.IGNORE_CASE)
    private val MASK_OR_DIGITS = Regex("""(?<![\p{L}])[xX*•]+(?![\p{L}])|(?<![\p{L}])[xX*•]*\d+|\d+""")
    private val SELF_TRANSFER = Regex("""(?:^|[\n,|\t])\s*"?self[\s\-]*transfer""", RegexOption.IGNORE_CASE)

    /**
     * A real name or merchant: something is left after generic words, numbers, masks and bank names.
     * One letter is not a name ("FROM A" is what's left of "IMPS FROM A/C XX1111").
     */
    fun isRealName(counterparty: String): Boolean =
        Banks.removeNames(counterparty).replace(GENERIC, " ").replace(MASK_OR_DIGITS, " ").count(Char::isLetter) >= 2

    /**
     * Accounts spec 5a, for the side on [ownLast4] against the other account [peerLast4]:
     * OWN_ACCOUNT when it names that account, says "Self transfer" or carries one of the user's
     * names / UPI IDs; else THIRD_PARTY when a counterparty is a real name that is neither the
     * user nor one of their accounts; else NONE.
     */
    fun transferEvidence(counterparties: List<String>, narrations: List<String>, ownLast4: String?, peerLast4: String?, book: AccountBook): TransferEvidence {
        val texts = counterparties + narrations
        if (texts.any { SELF_TRANSFER.containsMatchIn(it) } || book.isSelf(counterparties, narrations.joinToString("\n")) ||
            peerLast4 != null && (counterparties.asSequence().flatMap { book.namedAccounts(it, ownLast4, isCounterparty = true) } +
                narrations.asSequence().flatMap { book.namedAccounts(it, ownLast4) }).any { book.same(it.last4, peerLast4) } ||
            namesWallet(counterparties, book.find(peerLast4))
        ) return TransferEvidence.OWN_ACCOUNT
        // A shortened name ("SHUBHAM YAD…") may be the user's own: it is no proof of somebody else.
        val third = counterparties.any { c -> isRealName(c) && !book.isSelf(listOf(c)) && !book.namesMine(c) && narrations.none { PayeeName.isShortened(c, it) } }
        return if (third) TransferEvidence.THIRD_PARTY else TransferEvidence.NONE
    }

    /**
     * A top-up names the wallet it goes to ("ADD MONEY PAYTM"), not its number: that is naming the other
     * account (rule 3). Counterparties only, and not UPI IDs: "niraj@paytm" is a person.
     */
    private fun namesWallet(counterparties: List<String>, peer: Account?): Boolean {
        val name = peer?.takeIf { it.mine && it.type.isWalletLike }?.bank?.takeIf { it.length >= 3 && it != "Account" } ?: return false
        val word = Regex("""(?<![\p{L}])${Regex.escape(name)}(?![\p{L}])""", RegexOption.IGNORE_CASE)
        return counterparties.any { '@' !in it && word.containsMatchIn(it) }
    }

    /**
     * True when [a] and [b] must not be auto-linked, or asked about, as an own-account transfer:
     * one went to / came from somebody else and neither says it's the user's own. Money arriving
     * on a credit card is a bill payment (rule 2), matched on amount and date: not judged here.
     */
    fun thirdPartyBlocks(a: Side, b: Side, book: AccountBook): Boolean {
        val credit = if (a.direction == Direction.CREDIT) a else b
        if (book.type(credit.last4) == AccountType.CREDIT_CARD) return false
        val ea = transferEvidence(a.counterparties, a.narrations, a.last4, b.last4, book)
        val eb = transferEvidence(b.counterparties, b.narrations, b.last4, a.last4, book)
        if (ea == TransferEvidence.OWN_ACCOUNT || eb == TransferEvidence.OWN_ACCOUNT) return false
        return ea == TransferEvidence.THIRD_PARTY || eb == TransferEvidence.THIRD_PARTY
    }

    /**
     * Rule 1: a debit on one MINE account and a credit of the same amount on another MINE account
     * within the live window (statement rows: same or next day) are one transfer. A credit-card
     * payment (credit on the card) may come up to 3 days after the bank debit. A purchase on a
     * credit card is never half of a transfer, and third-party evidence blocks the link ([thirdPartyBlocks]).
     */
    fun canPair(a: Side, b: Side, book: AccountBook, zone: ZoneId = ZoneId.systemDefault()): Boolean {
        if (!book.enabled) return false
        if (a.amountPaise != b.amountPaise || a.direction == b.direction) return false
        if (a.kind in NO_PAIR || b.kind in NO_PAIR) return false
        val la = a.last4 ?: return false
        val lb = b.last4 ?: return false
        if (!book.isMine(la) || !book.isMine(lb) || book.same(la, lb)) return false
        val (debit, credit) = if (a.direction == Direction.DEBIT) a to b else b to a
        if (book.type(debit.last4) == AccountType.CREDIT_CARD) return false
        if (thirdPartyBlocks(a, b, book)) return false
        val dt = abs(a.timestamp - b.timestamp)
        return when {
            book.type(credit.last4) == AccountType.CREDIT_CARD -> dt <= CARD_PAYMENT_WINDOW_MS
            a.statementOnly || b.statementOnly -> abs(day(a.timestamp, zone) - day(b.timestamp, zone)) <= 1
            else -> dt <= Matcher.LIVE_WINDOW_MS
        }
    }

    /**
     * One-to-one pairs among [sides] (ids not already linked), closest in time first; a side with
     * two equally close partners is left alone (the user is asked instead). [rejected] pairs the
     * user said no to are never paired.
     */
    fun pairs(sides: List<Side>, book: AccountBook, rejected: Set<Pair<Long, Long>> = emptySet(), zone: ZoneId = ZoneId.systemDefault()): List<Pair<Long, Long>> {
        if (!book.enabled) return emptyList()
        val candidates = mutableListOf<Triple<Side, Side, Long>>()
        for ((_, bucket) in sides.filter { it.last4 != null && it.kind !in NO_PAIR }.groupBy { it.amountPaise }) {
            val debits = bucket.filter { it.direction == Direction.DEBIT }
            val credits = bucket.filter { it.direction == Direction.CREDIT }
            if (debits.isEmpty() || credits.isEmpty()) continue
            for (d in debits) for (c in credits) {
                if (key(d.id, c.id) in rejected) continue
                if (canPair(d, c, book, zone)) candidates += Triple(d, c, abs(d.timestamp - c.timestamp))
            }
        }
        val out = mutableListOf<Pair<Long, Long>>()
        val used = HashSet<Long>()
        val sorted = candidates.sortedWith(compareBy<Triple<Side, Side, Long>> { it.third }.thenBy { minOf(it.first.id, it.second.id) }.thenBy { maxOf(it.first.id, it.second.id) })
        for ((d, c, dt) in sorted) {
            if (d.id in used || c.id in used) continue
            // Ambiguous: another free partner just as close.
            val tie = sorted.any { (d2, c2, dt2) -> dt2 == dt && (d2.id == d.id) != (c2.id == c.id) && d2.id !in used && c2.id !in used }
            if (tie) { used += d.id; used += c.id; continue }
            out += d.id to c.id
            used += d.id; used += c.id
        }
        return out
    }

    fun key(a: Long, b: Long) = minOf(a, b) to maxOf(a, b)

    /** A bank debit paying a card: its transfer peer, or the card its text names ("To HDFC CC XX5678"). */
    data class CardBillRow(val txnId: Long, val accountLast4: String?, val peerLast4: String?, val raw: String, val counterparty: String? = null)

    /** Which of the user's credit cards each bill-payment debit pays (for Paid / Partly paid), when it can be told. */
    fun cardPayments(rows: List<CardBillRow>, book: AccountBook): Map<Long, String> {
        val out = HashMap<Long, String>()
        for (r in rows) {
            if (r.txnId in out) continue
            val peer = r.peerLast4?.let { book.find(it) }?.takeIf { it.type == AccountType.CREDIT_CARD }
            val card = peer ?: book.namedAccount(r.raw, r.accountLast4, listOfNotNull(r.counterparty))?.takeIf { it.type == AccountType.CREDIT_CARD }
            if (card != null) out[r.txnId] = card.last4
        }
        return out
    }

    private fun day(ts: Long, zone: ZoneId) = Instant.ofEpochMilli(ts).atZone(zone).toLocalDate().toEpochDay()
}

/** Suggestions for the "You" section: names and UPI IDs seen on transfers between the user's own accounts. */
object SelfIdSuggestions {
    data class Side(val id: Long, val direction: Direction, val counterparties: List<String>, val peerId: Long?)

    fun suggest(sides: List<Side>, saved: List<SelfId>, max: Int = 6): List<SelfId> {
        val have = saved.map { it.value }.toSet()
        val out = LinkedHashMap<String, SelfId>()
        for (s in sides) {
            if (s.peerId == null) continue
            for (cp in s.counterparties) {
                val kind = SelfId.kindOf(cp)
                val v = SelfId.normalize(cp, kind) ?: continue
                // "Self transfer to Kotak Mahindra Bank XX2222" or a bank's name is not the user's name.
                if (v.length < 3 || v in have || !AccountRules.isRealName(cp) || cp.startsWith("self transfer", ignoreCase = true)) continue
                out.putIfAbsent(v, SelfId(v, kind))
            }
        }
        return out.values.take(max)
    }
}

/** The account number a statement file names, for preselecting the account on import. */
object StatementAccount {
    private val LABELLED = Regex("""(?i)\b(?:a/?c|acct|account)\s*(?:no\.?|number|num|#)?\s*[:.\-]?\s*([x*•\d][x*•\d\s-]{1,30}\d)""")
    private val MASKED = Regex("""(?i)[x*•]{3,}[\s-]?(\d{3,6})\b""")

    /** Last 4 digits (fewer if the bank prints fewer) of the account number in the header of [text], or null. */
    private val COLUMN_HEADER = Regex("""(?i)\b(narration|description|particulars|transaction details|remarks)\b""")
    private val DATED_ROW = Regex("""^\W*\d{1,2}[/\-. ](?:\d{1,2}|[A-Za-z]{3})[/\-. ]\d{2,4}\b.*\d+\.\d{2}""")

    /** The statement's header: everything before the column header or the first dated row with an amount. */
    fun header(text: String): String {
        val out = StringBuilder()
        for (line in text.take(6000).lineSequence()) {
            if (COLUMN_HEADER.containsMatchIn(line) || DATED_ROW.containsMatchIn(line)) break
            out.append(line).append('\n')
        }
        return out.toString()
    }

    fun last4(text: String): String? {
        val head = header(text)
        LABELLED.findAll(head).forEach { m ->
            val digits = m.groupValues[1].filter { it.isDigit() }
            val tail = Regex("""(\d{3,})$""").find(m.groupValues[1].replace(Regex("""[\s-]"""), ""))?.groupValues?.get(1)
            if (tail != null && digits.length >= 3) return tail.takeLast(4)
        }
        return MASKED.find(head)?.groupValues?.get(1)?.takeLast(4)
    }

    /** The account to preselect: the one ending in the statement's digits, among [choices]. */
    fun preselect(text: String, choices: List<Account>): Account? {
        val l4 = last4(text) ?: return null
        return choices.firstOrNull { Matcher.sameAccount(it.last4, l4) }
    }
}
