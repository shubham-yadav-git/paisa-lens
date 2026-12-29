package com.shubhamy.paisalens.core

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit

enum class CardPayState { NO_STATEMENT, PAID, PARTLY_PAID, DUE, OVERDUE }

data class CardSummary(
    val last4: String,
    val issuer: String,
    /** The latest statement (the first SMS about it, when reminders repeat it). */
    val statement: CardEvent?,
    val state: CardPayState,
    /** Bill payments seen since the statement. */
    val paidPaise: Long,
    /** Days until the due date; negative when overdue, null without a due date. */
    val daysLeft: Long?,
    val cycleSpendPaise: Long,
    val creditLimitPaise: Long?,
    val availableLimitPaise: Long?,
    val utilisation: Double?,
    /** The purchases in [cycleSpendPaise]. */
    val cycleDrill: TxnFilter = TxnFilter(basis = Basis.COUNTED),
    /** The bill payments in [paidPaise]. */
    val paidDrill: TxnFilter = TxnFilter(basis = Basis.COUNTED, ids = emptySet()),
    /** The user's nickname for the card. */
    val nickname: String? = null,
) {
    val totalDuePaise get() = statement?.amountPaise ?: 0L
    /** What is still to pay on the latest statement. */
    val remainingPaise get() = when (state) {
        CardPayState.DUE, CardPayState.OVERDUE, CardPayState.PARTLY_PAID -> (totalDuePaise - paidPaise).coerceAtLeast(0)
        else -> 0L
    }
    val title get() = nickname ?: "$issuer ••$last4"
    /** "Travel card (HDFC ••5678)" in detail screens. */
    val fullTitle get() = nickname?.let { "$it ($issuer ••$last4)" } ?: "$issuer ••$last4"
    /** Upcoming / reminders: "HDFC card bill" or "Travel card bill". */
    val billTitle get() = "${nickname ?: "$issuer card"} bill"
}

/** Per-card view from card events and transactions. Mirrored in Cards.swift. */
object Cards {
    private const val DAY = 86_400_000L
    private val CRED = Regex("""\bcred\b""", RegexOption.IGNORE_CASE)

    /** [paysCard]: bank debit id → the card it pays, when known ([AccountRules.cardPayments]). */
    fun summaries(events: List<CardEvent>, txns: List<TxnView>, now: Long, zone: ZoneId = ZoneId.systemDefault(), paysCard: Map<Long, String> = emptyMap()): List<CardSummary> {
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val pays = whichCard(events, txns, paysCard)
        return events.groupBy { it.cardLast4 }.map { (last4, list) -> summary(last4, list, txns, now, today, pays) }
            .sortedWith(compareBy<CardSummary> { it.state !in setOf(CardPayState.DUE, CardPayState.OVERDUE, CardPayState.PARTLY_PAID) }
                .thenBy { it.statement?.dueDate ?: LocalDate.MAX }.thenBy { it.issuer })
    }

    fun summary(last4: String, events: List<CardEvent>, txns: List<TxnView>, now: Long, today: LocalDate, paysCard: Map<Long, String> = emptyMap()): CardSummary {
        val issuer = events.maxBy { it.timestamp }.issuer
        val st = latestStatement(events)
        val payments = st?.let { paymentsSince(last4, issuer, it.timestamp, txns, paysCard) } ?: emptyList()
        val paid = payments.sumOf { it.amountPaise }
        val since = st?.timestamp ?: (now - 30 * DAY)
        val title = "$issuer ••$last4"
        val creditLimit = events.filter { it.type == CardEventType.CREDIT_LIMIT }.maxByOrNull { it.timestamp }?.amountPaise
        val available = events.filter { it.type == CardEventType.LIMIT }.maxByOrNull { it.timestamp }?.amountPaise
        return CardSummary(
            last4, issuer, st, state(st, paid, today), paid,
            st?.dueDate?.let { ChronoUnit.DAYS.between(today, it) },
            cycleSpend(last4, since, txns), creditLimit, available, utilisation(creditLimit, available),
            cycleDrill = cycleFilter(last4, since).copy(title = if (st != null) "Spent since statement" else "Spent, last 30 days", subtitle = title).copy(basis = Basis.COUNTED),
            paidDrill = TxnFilter(ids = payments.mapTo(HashSet()) { it.id }, title = "Bill payments", subtitle = "$title · since the statement").copy(basis = Basis.COUNTED),
        )
    }

    /**
     * Newest statement. A due-date reminder repeats the statement, so events for the same
     * due date count as one, dated by the first of them (a reminder after paying must not undo "Paid").
     */
    fun latestStatement(events: List<CardEvent>): CardEvent? {
        val statements = events.filter { it.type == CardEventType.STATEMENT }
        val newest = statements.maxByOrNull { it.timestamp } ?: return null
        // Same card, total and due date within 45 days = the same statement.
        return statements.filter { it.dueDate == newest.dueDate && it.amountPaise == newest.amountPaise && newest.timestamp - it.timestamp <= 45 * DAY }
            .minBy { it.timestamp }
    }

    /** In [whichCard]'s answer: the debit pays one of several cards and nothing says which. */
    const val UNCLEAR = ""

    /**
     * [known] plus an answer for every other bill payment that could be for more than one card ("CRED",
     * or a bank with two cards): the card whose number it names, else the only one whose bill at that
     * time was exactly this amount, else [UNCLEAR]. One payment never pays two cards: a card wrongly
     * shown as paid costs a late fee, one wrongly shown as due only a look.
     */
    fun whichCard(events: List<CardEvent>, txns: List<TxnView>, known: Map<Long, String> = emptyMap()): Map<Long, String> {
        val cards = events.groupBy { it.cardLast4 }
        if (cards.size < 2) return known
        val out = HashMap(known)
        for (t in txns) {
            if (t.id in known || !isBillPayment(t) || t.direction != Direction.DEBIT) continue
            val fits = cards.filter { (last4, list) -> couldPay(t, last4, list.maxBy { it.timestamp }.issuer) }
            if (fits.size < 2) continue
            val name = t.counterparty ?: t.merchant
            out[t.id] = fits.keys.singleOrNull { name.contains(it) }
                ?: fits.filter { (_, list) -> latestStatement(list.filter { it.timestamp < t.timestamp })?.amountPaise == t.amountPaise }.keys.singleOrNull()
                ?: UNCLEAR
        }
        return out
    }

    private fun isBillPayment(t: TxnView) = t.counts && (t.kind == Kind.BILL_PAYMENT || t.category == Category.CARD_BILL)

    /** A bank debit whose payee is CRED, this card's bank or this card. */
    private fun couldPay(t: TxnView, last4: String, issuer: String): Boolean {
        val issuerWord = issuer.substringBefore(' ').lowercase()
        val name = t.counterparty ?: t.merchant
        return t.direction == Direction.DEBIT && t.accountLast4 != last4 &&
            (CRED.containsMatchIn(name) || (issuerWord.length >= 2 && name.lowercase().contains(issuerWord)) || name.contains(last4))
    }

    /**
     * Bill payments after [since]: credits on the card itself (BILL_PAYMENT, same last4), or,
     * when the card's own SMS didn't arrive, bank debits paying the issuer or CRED. A bill payment
     * is kind BILL_PAYMENT or category CARD_BILL (set by the account rules, e.g. a statement row
     * naming the card).
     */
    fun paidSince(last4: String, issuer: String, since: Long, txns: List<TxnView>): Long = paymentsSince(last4, issuer, since, txns).sumOf { it.amountPaise }

    /** The payments [paidSince] adds up. With several cards, pass [whichCard]'s answer as [paysCard]. */
    fun paymentsSince(last4: String, issuer: String, since: Long, txns: List<TxnView>, paysCard: Map<Long, String> = emptyMap()): List<TxnView> {
        val after = txns.filter { isBillPayment(it) && it.timestamp > since }
        val onCard = after.filter { it.direction == Direction.CREDIT && it.accountLast4 == last4 }
        if (onCard.isNotEmpty()) return onCard
        return after.filter { t ->
            // A debit known to pay a card counts for that card only.
            paysCard[t.id]?.let { return@filter t.direction == Direction.DEBIT && Matcher.sameAccount(it, last4) }
            couldPay(t, last4, issuer)
        }
    }

    fun state(statement: CardEvent?, paidPaise: Long, today: LocalDate): CardPayState = when {
        statement == null -> CardPayState.NO_STATEMENT
        // A nil statement counts as paid.
        paidPaise >= statement.amountPaise -> CardPayState.PAID
        paidPaise > 0 -> CardPayState.PARTLY_PAID
        statement.dueDate != null && statement.dueDate < today -> CardPayState.OVERDUE
        else -> CardPayState.DUE
    }

    /** Purchases on the card since [since] (the statement, or 30 days back). */
    fun cycleSpend(last4: String, since: Long, txns: List<TxnView>): Long {
        val f = cycleFilter(last4, since)
        return txns.filter { f.matches(it) }.sumOf { it.amountPaise }
    }

    /** Purchases on the card after [since] (strictly): debits of kind PAYMENT. Counted rows only ([Basis.COUNTED]). */
    fun cycleFilter(last4: String, since: Long) = TxnFilter(basis = Basis.COUNTED, from = since + 1, accountLast4 = last4, direction = Direction.DEBIT, kinds = setOf(Kind.PAYMENT))

    /** Share of the credit limit in use; null unless both the limit and the available limit are known. */
    fun utilisation(creditLimitPaise: Long?, availablePaise: Long?): Double? {
        if (creditLimitPaise == null || availablePaise == null || creditLimitPaise <= 0) return null
        return ((creditLimitPaise - availablePaise).toDouble() / creditLimitPaise).coerceIn(0.0, 1.0)
    }

    /** Sum still to pay across cards, for the net-worth line. */
    fun dues(cards: List<CardSummary>): Long = cards.sumOf { it.remainingPaise }
}
