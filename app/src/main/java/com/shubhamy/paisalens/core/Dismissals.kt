package com.shubhamy.paisalens.core

import java.time.LocalDate

/** What a dismissal hides. Stored by name in the `dismissals` table and in backups. */
enum class DismissalKind {
    /** One Upcoming occurrence; key = item key + "@" + expected epoch day. */
    SKIP,
    /** A merchant (or card bill) that isn't a regular bill: gone from Upcoming and reminders. */
    NOT_BILL,
    /** A bank account / meal card: gone from balances and net worth. */
    HIDE_ACCOUNT,
    /** A credit card: gone from Credit cards, net worth, Upcoming and reminders. */
    HIDE_CARD,
}

/** A row of the `dismissals` table. [untilEpochDay] null = forever. */
data class Dismissal(val key: String, val kind: DismissalKind, val untilEpochDay: Long?, val createdAt: Long) {
    fun activeOn(today: LocalDate) = untilEpochDay == null || untilEpochDay >= today.toEpochDay()
}

/**
 * Keys and filters for dismissed / hidden items. Mirrored in Dismissals.swift.
 *
 * Keys: a recurring bill is its merchant's [Similarity.key] (the name, lower-cased, when that is
 * empty); a card bill and a card are "card:<last4>"; an account is "acct:<last4>"; a skipped
 * occurrence is "<item key>@<expected epoch day>", e.g. "netflix@20814" or "card:4002@20816". Same keys on iOS.
 */
object Dismissals {
    /** How long after the expected day a SKIP row is kept (Upcoming shows items up to 7 days overdue). */
    const val SKIP_KEEP_DAYS = 7L

    fun merchantKey(name: String): String = Similarity.key(name).ifEmpty { name.trim().lowercase() }
    fun cardKey(last4: String) = "card:$last4"
    fun accountKey(last4: String) = "acct:$last4"

    /** The NOT_BILL key of an Upcoming item. */
    fun itemKey(u: UpcomingItem): String = u.cardLast4?.let(::cardKey) ?: merchantKey(u.title)
    fun skipKey(itemKey: String, date: LocalDate) = "$itemKey@${date.toEpochDay()}"
    fun skipKey(u: UpcomingItem) = skipKey(itemKey(u), u.date)

    fun skip(u: UpcomingItem, now: Long) = Dismissal(skipKey(u), DismissalKind.SKIP, u.date.toEpochDay() + SKIP_KEEP_DAYS, now)
    fun notBill(u: UpcomingItem, now: Long) = Dismissal(itemKey(u), DismissalKind.NOT_BILL, null, now)
    fun hideCard(last4: String, now: Long) = Dismissal(cardKey(last4), DismissalKind.HIDE_CARD, null, now)
    fun hideAccount(last4: String, now: Long) = Dismissal(accountKey(last4), DismissalKind.HIDE_ACCOUNT, null, now)

    /** The active dismissals, indexed for filtering. */
    class Active(all: List<Dismissal>, today: LocalDate) {
        val list = all.filter { it.activeOn(today) }
        private val byKind = list.groupBy { it.kind }.mapValues { (_, l) -> l.map { it.key }.toSet() }
        private fun keys(k: DismissalKind) = byKind[k].orEmpty()

        fun cardHidden(last4: String) = cardKey(last4) in keys(DismissalKind.HIDE_CARD)
        fun accountHidden(last4: String) = accountKey(last4) in keys(DismissalKind.HIDE_ACCOUNT)
        fun notBill(itemKey: String) = itemKey in keys(DismissalKind.NOT_BILL)
        fun skipped(itemKey: String, date: LocalDate) = skipKey(itemKey, date) in keys(DismissalKind.SKIP)

        /** Hidden from Upcoming: skipped occurrence, not a bill, or the card is hidden. */
        fun hides(u: UpcomingItem): Boolean {
            val k = itemKey(u)
            return notBill(k) || skipped(k, u.date) || (u.cardLast4 != null && cardHidden(u.cardLast4))
        }

        /** Card bill reminders for this card and due date are off. */
        fun silencesCard(last4: String, due: LocalDate) = cardHidden(last4) || notBill(cardKey(last4)) || skipped(cardKey(last4), due)

        companion object { val NONE = Active(emptyList(), LocalDate.MIN) }
    }

    /** A dismissed Upcoming item as listed under "Hidden items", with a readable title. */
    data class HiddenItem(val dismissal: Dismissal, val title: String, val detail: String)

    /** Titles for SKIP / NOT_BILL rows from the names still around (recurring merchants, cards, transactions). */
    fun hiddenUpcoming(active: Active, names: Map<String, String>): List<HiddenItem> =
        active.list.filter { it.kind == DismissalKind.SKIP || it.kind == DismissalKind.NOT_BILL }
            .sortedByDescending { it.createdAt }
            .map { d ->
                val base = if (d.kind == DismissalKind.SKIP) d.key.substringBeforeLast('@') else d.key
                val title = names[base] ?: base.removePrefix("card:").let { if (base.startsWith("card:")) "Card ••$it bill" else it.replaceFirstChar(Char::uppercase) }
                val detail = if (d.kind == DismissalKind.SKIP) {
                    val day = d.key.substringAfterLast('@').toLongOrNull()?.let(LocalDate::ofEpochDay)
                    "Skipped once" + (day?.let { " · ${it.dayOfMonth} ${it.month.name.take(3).lowercase().replaceFirstChar(Char::uppercase)}" } ?: "")
                } else "Not a regular bill"
                HiddenItem(d, title, detail)
            }
}
