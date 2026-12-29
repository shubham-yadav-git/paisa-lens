package com.shubhamy.paisalens.core

import com.shubhamy.paisalens.core.AccountRules.Facts
import com.shubhamy.paisalens.core.Matcher.Decision
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDateTime
import java.time.YearMonth
import java.time.ZoneId

/** Pure rules of the accounts spec: detection, names, self IDs, section 5 rules, statement preselection. */
class AccountsTest {
    private val zone = ZoneId.of("Asia/Kolkata")
    private val month = YearMonth.of(2026, 12)
    private fun ts(d: Int, h: Int = 12, m: Int = 0) = LocalDateTime.of(2026, 12, d, h, m).atZone(zone).toInstant().toEpochMilli()
    private val min = 60_000L

    private fun usage(last4: String, sender: String, n: Int = 3, src: Source = Source.SMS, debitCard: Int = 0, creditCard: Int = 0) =
        AccountUsage(last4, sender, src, n, ts(20), debitCard, creditCard)

    private fun acct(last4: String, type: AccountType = AccountType.SAVINGS, bank: String = "HDFC", mine: Boolean = true, linkedTo: String? = null, nickname: String? = null) =
        Account(AccountSetting.keyOf(last4), last4, bank, type, type, nickname, mine, linkedTo, manual = false, stored = true)

    private fun book(vararg a: Account, self: List<SelfId> = emptyList()) = AccountBook(a.toList(), self)

    private var id = 0L
    private fun v(paise: Long, cat: Category, acct: String?, dir: Direction = Direction.DEBIT, kind: Kind = Kind.PAYMENT, at: Long = ts(10), merchant: String = "Shop", b: AccountBook = AccountBook.EMPTY) =
        TxnView(++id, paise, dir, kind, cat, merchant, at, Channel.UPI, true, false, acct, merchant,
            notMine = b.isNotMine(acct), rollupLast4 = b.rootLast4(acct), accountName = acct?.let { b.rootName(it) })

    // ---- auto-detection ----

    @Test fun detectsAccountsFromRecordsCardEventsAndMealCards() {
        val events = listOf(CardEvent(CardEventType.STATEMENT, "5678", "HDFC", 10_000_00, null, null, ts(1)))
        val got = AccountDetect.detect(listOf(
            usage("1234", "AD-HDFCBK", n = 9), usage("1234", "statement.pdf", src = Source.STATEMENT, n = 40),
            usage("9999", "VM-HDFCBK", debitCard = 2),
            usage("7777", "VM-PLUXEE"),
            usage("4321", "AD-ICICIT", creditCard = 3),
        ), mapOf("1234" to (45 to ts(20))), events).associateBy { it.last4 }
        assertEquals(setOf("1234", "9999", "7777", "4321", "5678"), got.keys)
        assertEquals(AccountType.SAVINGS, got["1234"]!!.type)
        assertEquals("HDFC", got["1234"]!!.bank)
        assertEquals(45, got["1234"]!!.txnCount)
        assertEquals("acct:1234", got["1234"]!!.key)
        assertEquals(AccountType.DEBIT_CARD, got["9999"]!!.type)
        assertEquals(AccountType.MEAL_CARD, got["7777"]!!.type)
        assertEquals("Pluxee", got["7777"]!!.bank)
        assertEquals(AccountType.CREDIT_CARD, got["4321"]!!.type)
        assertEquals(AccountType.CREDIT_CARD, got["5678"]!!.type)
        assertEquals("HDFC", got["5678"]!!.bank)
        assertTrue(got.values.all { it.mine && !it.stored })
    }

    @Test fun sameLast4AtTwoBanksKeepsOneRowWithTheMostFrequentBank() {
        val got = AccountDetect.detect(listOf(usage("1234", "AD-HDFCBK", n = 2), usage("1234", "AD-SBIINB", n = 7)), emptyMap(), emptyList())
        assertEquals("SBI", got.single().bank)
    }

    // ---- names, stored edits ----

    @Test fun nicknameIsShownAndStoredEditsWinOverDetection() {
        val detected = AccountDetect.detect(listOf(usage("1234", "AD-HDFCBK")), emptyMap(), emptyList())
        val b = AccountBook.build(listOf(AccountSetting("acct:1234", "1234", null, null, "Salary account")), emptyList(), detected)
        assertEquals("Salary account", b.shortName("1234"))
        assertEquals("Salary account (HDFC ••1234)", b.fullName("1234"))
        assertEquals("HDFC ••1234", AccountBook.build(emptyList(), emptyList(), detected).shortName("1234"))
        // The type falls back to the guess when the user didn't pick one.
        assertEquals(AccountType.SAVINGS, b.type("1234"))
        // "XX1234" on a record finds the same account.
        assertEquals("Salary account", b.find("XX1234")?.nickname)
    }

    @Test fun manualAccountWithSixDigitsCoversRecordsShowingFour() {
        val detected = AccountDetect.detect(listOf(usage("3456", "AD-SBIINB")), emptyMap(), emptyList())
        val b = AccountBook.build(listOf(AccountSetting("acct:123456", "123456", "SBI", AccountType.SAVINGS, "Joint", manual = true)), emptyList(), detected)
        assertEquals(1, b.accounts.size)
        assertEquals("Joint", b.shortName("3456"))
    }

    // ---- self IDs ----

    @Test fun selfIdsAreNormalisedAndMatchByNameSimilarityOrExactVpa() {
        assertEquals("SHUBHAM YADAV", SelfId.normalize("  shubham   yadav ", SelfIdKind.NAME))
        assertEquals("shubham@okhdfc", SelfId.normalize(" Shubham@OKHDFC ", SelfIdKind.VPA))
        assertNull(SelfId.normalize("  ", SelfIdKind.NAME))
        val b = book(acct("1234"), self = listOf(SelfId("SHUBHAM YADAV", SelfIdKind.NAME), SelfId("shubham@okhdfc", SelfIdKind.VPA)))
        assertTrue(b.isSelf(listOf("Shubham Yadav")))
        assertTrue(b.isSelf(listOf("SHUBHAM  YADAV ")))
        assertTrue(b.isSelf(listOf("shubham@okhdfc")))
        assertTrue(b.isSelf(emptyList(), "UPI/DR/436512340007/shubham@okhdfc/HDFC"))
        assertFalse(b.isSelf(listOf("shubham@okhdfcx")))
        assertFalse(b.isSelf(listOf("SWIGGY")))
        assertFalse(book(acct("1234")).isSelf(listOf("Shubham Yadav")))
        // Short names match only at a word boundary.
        val short = book(acct("1234"), self = listOf(SelfId("A SHARMA", SelfIdKind.NAME), SelfId("S YADAV", SelfIdKind.NAME)))
        assertFalse(short.isSelf(listOf("NEHA SHARMA")))
        assertFalse(short.isSelf(listOf("VIKAS YADAV")))
        assertTrue(short.isSelf(listOf("Mr S Yadav")))
        assertTrue(short.isSelf(listOf("A SHARMA")))
    }

    @Test fun selfIdSuggestionsComeFromLinkedTransfers() {
        val s = SelfIdSuggestions.suggest(listOf(
            SelfIdSuggestions.Side(1, Direction.DEBIT, listOf("shubham@okhdfc"), 2),
            SelfIdSuggestions.Side(2, Direction.CREDIT, listOf("SHUBHAM YADAV"), 1),
            SelfIdSuggestions.Side(3, Direction.DEBIT, listOf("SWIGGY"), null),
        ), saved = listOf(SelfId("SHUBHAM YADAV", SelfIdKind.NAME)))
        assertEquals(listOf(SelfId("shubham@okhdfc", SelfIdKind.VPA)), s)
    }

    // ---- rule 1: own transfers ----

    private fun side(id: Long, dir: Direction, last4: String?, at: Long, stmt: Boolean = false, kind: Kind = Kind.PAYMENT, paise: Long = 10_000_00) =
        AccountRules.Side(id, paise, dir, kind, last4, at, stmt)

    @Test fun ownAccountsPairWithinTheLiveWindowAndStatementsSameOrNextDay() {
        val b = book(acct("1234"), acct("9876", bank = "SBI"))
        assertTrue(AccountRules.canPair(side(1, Direction.DEBIT, "1234", ts(5, 9)), side(2, Direction.CREDIT, "9876", ts(5, 9, 8)), b, zone))
        assertFalse(AccountRules.canPair(side(1, Direction.DEBIT, "1234", ts(5, 9)), side(2, Direction.CREDIT, "9876", ts(5, 9, 11)), b, zone))
        assertTrue(AccountRules.canPair(side(1, Direction.DEBIT, "1234", ts(5, 23), stmt = true), side(2, Direction.CREDIT, "9876", ts(6, 1), stmt = true), b, zone))
        assertFalse(AccountRules.canPair(side(1, Direction.DEBIT, "1234", ts(5), stmt = true), side(2, Direction.CREDIT, "9876", ts(7), stmt = true), b, zone))
        // Same direction, different amount, refunds, same account, no account: no.
        assertFalse(AccountRules.canPair(side(1, Direction.DEBIT, "1234", ts(5)), side(2, Direction.DEBIT, "9876", ts(5)), b, zone))
        assertFalse(AccountRules.canPair(side(1, Direction.DEBIT, "1234", ts(5)), side(2, Direction.CREDIT, "9876", ts(5), paise = 1), b, zone))
        assertFalse(AccountRules.canPair(side(1, Direction.DEBIT, "1234", ts(5)), side(2, Direction.CREDIT, "9876", ts(5), kind = Kind.REFUND), b, zone))
        assertFalse(AccountRules.canPair(side(1, Direction.DEBIT, "1234", ts(5)), side(2, Direction.CREDIT, "1234", ts(5)), b, zone))
        assertFalse(AccountRules.canPair(side(1, Direction.DEBIT, "1234", ts(5)), side(2, Direction.CREDIT, null, ts(5)), b, zone))
        // Without account knowledge nothing is auto-linked.
        assertFalse(AccountRules.canPair(side(1, Direction.DEBIT, "1234", ts(5)), side(2, Direction.CREDIT, "9876", ts(5)), AccountBook.EMPTY, zone))
    }

    @Test fun notMineSideIsNeverAnOwnTransfer() {
        val b = book(acct("1234"), acct("9876", mine = false))
        assertFalse(AccountRules.canPair(side(1, Direction.DEBIT, "1234", ts(5)), side(2, Direction.CREDIT, "9876", ts(5)), b, zone))
    }

    @Test fun cardPaymentPairsUpToThreeDaysButACardPurchaseNever() {
        val b = book(acct("1234"), acct("5678", AccountType.CREDIT_CARD))
        assertTrue(AccountRules.canPair(side(1, Direction.DEBIT, "1234", ts(5)), side(2, Direction.CREDIT, "5678", ts(7)), b, zone))
        assertFalse(AccountRules.canPair(side(1, Direction.DEBIT, "1234", ts(5)), side(2, Direction.CREDIT, "5678", ts(9)), b, zone))
        assertFalse(AccountRules.canPair(side(1, Direction.DEBIT, "5678", ts(5)), side(2, Direction.CREDIT, "1234", ts(5)), b, zone))
    }

    @Test fun linkedDebitCardAndItsAccountAreOneAccount() {
        val b = book(acct("1234"), acct("9999", AccountType.DEBIT_CARD, linkedTo = "acct:1234"))
        assertTrue(b.same("9999", "1234"))
        assertEquals("1234", b.rootLast4("9999"))
        assertFalse(AccountRules.canPair(side(1, Direction.DEBIT, "9999", ts(5)), side(2, Direction.CREDIT, "1234", ts(5)), b, zone))
    }

    @Test fun pairsAreOneToOneClosestFirstAndTiesAreLeftAlone() {
        val b = book(acct("1234"), acct("9876"), acct("5555"))
        val p = AccountRules.pairs(listOf(side(1, Direction.DEBIT, "1234", ts(5, 9)), side(2, Direction.CREDIT, "9876", ts(5, 9, 5)),
            side(3, Direction.CREDIT, "5555", ts(5, 9, 2))), b, zone = zone)
        assertEquals(listOf(1L to 3L), p)
        // Two equally close partners: ask instead.
        val tie = AccountRules.pairs(listOf(side(1, Direction.DEBIT, "1234", ts(5, 9)), side(2, Direction.CREDIT, "9876", ts(5, 9, 3)),
            side(3, Direction.CREDIT, "5555", ts(5, 9, 3))), b, zone = zone)
        assertTrue(tie.isEmpty())
        // The user said no to this pair.
        assertTrue(AccountRules.pairs(listOf(side(1, Direction.DEBIT, "1234", ts(5, 9)), side(2, Direction.CREDIT, "9876", ts(5, 9, 3))), b, setOf(1L to 2L), zone).isEmpty())
    }

    @Test fun narrationNamingAnotherOwnAccountIsATransfer() {
        val b = book(acct("1234"), acct("9876", bank = "SBI"))
        fun cat(narr: String, dir: Direction = Direction.DEBIT) = AccountRules.category(Facts(dir, Kind.PAYMENT, "1234", "X", narration = narr), b)
        assertEquals(Category.TRANSFER, cat("NEFT TRANSFER TO XXXX9876 SELF"))
        // After "from" a number in the text alone names nobody; inside a counterparty it does. (Pairing with the
        // other side still links it: see ThirdPartyTransferTest.)
        assertEquals(Category.INCOME, cat("IMPS FROM A/C XX9876", Direction.CREDIT))
        assertEquals(Category.TRANSFER, AccountRules.category(Facts(Direction.CREDIT, Kind.PAYMENT, "1234", "A/C XX9876", narration = "IMPS FROM A/C XX9876"), b))
        // Own account, helpline numbers, "BLOCK 9876" without a mask, unknown accounts: not a transfer.
        assertEquals(Category.OTHER, cat("Sent from A/C *1234. Not you? Call 18002586161"))
        assertEquals(Category.OTHER, cat("To dispute SMS BLOCK 9876 to 9215676766"))
        assertEquals(Category.OTHER, cat("TRANSFER TO XXXX4444"))
        // A debit card is how money left, not where it went.
        val withCard = book(acct("1234"), acct("9999", AccountType.DEBIT_CARD))
        assertEquals(Category.OTHER, AccountRules.category(Facts(Direction.DEBIT, Kind.PAYMENT, "1234", "X", narration = "Debited from A/c XX1234 via Debit Card XX9999 at X"), withCard))
    }

    @Test fun selfNameOrVpaCounterpartyIsATransfer() {
        val b = book(acct("1234"), self = listOf(SelfId("SHUBHAM YADAV", SelfIdKind.NAME)))
        assertEquals(Category.TRANSFER, AccountRules.category(Facts(Direction.DEBIT, Kind.PAYMENT, "1234", "Shubham Yadav"), b))
        assertEquals(Category.TRANSFER, AccountRules.category(Facts(Direction.CREDIT, Kind.PAYMENT, "1234", "SHUBHAM YADAV"), b))
        assertEquals(Category.PEOPLE, AccountRules.category(Facts(Direction.DEBIT, Kind.PAYMENT, "1234", "Rahul Kumar"), b))
    }

    // ---- rule 2: card bills ----

    @Test fun cardBillPaymentsAreNotSpendingAndTheCardsPaymentIsNotIncome() {
        val b = book(acct("1234"), acct("5678", AccountType.CREDIT_CARD, bank = "SBI Card"))
        fun cat(cp: String, narr: String = "", dir: Direction = Direction.DEBIT, a: String = "1234") = AccountRules.category(Facts(dir, Kind.PAYMENT, a, cp, narration = narr), b)
        assertEquals(Category.CARD_BILL, cat("CRED CLUB"))
        assertEquals(Category.CARD_BILL, cat("X", "BILLPAY SBI CARD 5678"))
        assertEquals(Category.CARD_BILL, cat("X", "NEFT towards credit card XX5678"))
        assertEquals(Category.CARD_BILL, cat("SBICARD"))
        // The card's "payment received" credit.
        assertEquals(Category.CARD_BILL, cat("PAYMENT RECEIVED", dir = Direction.CREDIT, a = "5678"))
        // A purchase on the card is still spending.
        assertEquals(Category.SHOPPING, cat("AMAZON", a = "5678"))
        // Money back on the card is a refund, whatever the source says the kind is (SMS kind or a statement's generic row).
        assertEquals(Category.REFUND, AccountRules.category(Facts(Direction.CREDIT, Kind.REFUND, "5678", "AMAZON"), b))
        assertEquals(Category.REFUND, cat("FUEL SURCHARGE WAIVER", dir = Direction.CREDIT, a = "5678"))
        assertEquals(Category.REFUND, cat("REWARD POINTS REDEMPTION", dir = Direction.CREDIT, a = "5678"))
        // Without a card of the user's, a "credit card" word on a plain payment changes nothing.
        assertEquals(Category.OTHER, AccountRules.category(Facts(Direction.DEBIT, Kind.PAYMENT, "1234", "X", narration = "credit card offers"), book(acct("1234"))))
    }

    @Test fun tenThousandCardSpendPlusTenThousandBillPaymentIsTenThousandSpent() {
        val b = book(acct("1234"), acct("5678", AccountType.CREDIT_CARD))
        val spend = AccountRules.category(Facts(Direction.DEBIT, Kind.PAYMENT, "5678", "AMAZON"), b)
        val bill = AccountRules.category(Facts(Direction.DEBIT, Kind.PAYMENT, "1234", "CRED"), b)
        val received = AccountRules.category(Facts(Direction.CREDIT, Kind.BILL_PAYMENT, "5678", null), b)
        val rows = listOf(v(10_000_00, spend, "5678", b = b), v(10_000_00, bill, "1234", b = b), v(10_000_00, received, "5678", Direction.CREDIT, Kind.BILL_PAYMENT, b = b))
        val s = Insights(zone).summary(rows, month)
        assertEquals(10_000_00, s.spentPaise)
        assertEquals(0L, s.incomePaise)
        assertEquals(s.spentPaise, s.spentDrill.run(rows, zone).totalPaise)
    }

    // ---- rules 3 and 4: wallets, meal cards, loans ----

    @Test fun walletMealCardAndLoanRules() {
        val b = book(acct("1234"), acct("3333", AccountType.WALLET, bank = "Paytm"), acct("7777", AccountType.MEAL_CARD, bank = "Pluxee"),
            acct("8888", AccountType.LOAN, bank = "Bajaj Finance"))
        fun cat(dir: Direction, a: String, cp: String?, narr: String = "", kind: Kind = Kind.PAYMENT) = AccountRules.category(Facts(dir, kind, a, cp, narration = narr), b)
        // Wallet: a load is not income, spends are spending.
        assertEquals(Category.WALLET, cat(Direction.CREDIT, "3333", null))
        assertEquals(Category.FOOD, cat(Direction.DEBIT, "3333", "SWIGGY"))
        assertEquals(Category.WALLET, cat(Direction.DEBIT, "1234", "X", "ADD MONEY TO WALLET XXXX3333"))
        // Meal card: a load is not income, spends are Food by default.
        assertEquals(Category.WALLET, cat(Direction.CREDIT, "7777", "ACME PVT LTD"))
        assertEquals(Category.FOOD, cat(Direction.DEBIT, "7777", "XYZ"))
        assertEquals(Category.GROCERIES, cat(Direction.DEBIT, "7777", "BLINKIT"))
        // Loan: EMI debits are spending (EMI), the loan's credit side is not income.
        assertEquals(Category.EMI, cat(Direction.DEBIT, "1234", "ACH D- EMI LOAN A/C XXXX8888", "ACH D- EMI LOAN A/C XXXX8888"))
        assertEquals(Category.EMI, cat(Direction.DEBIT, "8888", "BAJAJ"))
        assertEquals(Category.TRANSFER, cat(Direction.CREDIT, "8888", "EMI RECEIVED"))
        assertTrue(Category.EMI.isSpending)
        // Pairs: by the two accounts' types.
        assertEquals(Category.EMI, AccountRules.pairCategory(Direction.DEBIT, AccountType.SAVINGS, AccountType.LOAN))
        assertEquals(Category.TRANSFER, AccountRules.pairCategory(Direction.CREDIT, AccountType.LOAN, AccountType.SAVINGS))
        assertEquals(Category.WALLET, AccountRules.pairCategory(Direction.DEBIT, AccountType.SAVINGS, AccountType.WALLET))
        assertEquals(Category.CARD_BILL, AccountRules.pairCategory(Direction.DEBIT, AccountType.SAVINGS, AccountType.CREDIT_CARD))
        assertEquals(Category.TRANSFER, AccountRules.pairCategory(Direction.DEBIT, AccountType.SAVINGS, AccountType.CURRENT))
    }

    @Test fun withoutABookCategoriesAreUnchanged() {
        assertEquals(Categorizer.categorize("SWIGGY", Direction.DEBIT, Kind.PAYMENT), AccountRules.category(Facts(Direction.DEBIT, Kind.PAYMENT, "1234", "SWIGGY"), AccountBook.EMPTY))
        assertEquals(Category.TRANSFER, AccountRules.category(Facts(Direction.DEBIT, Kind.PAYMENT, "1234", "X", hasPeer = true), AccountBook.EMPTY))
        assertEquals(Category.REFUND, AccountRules.category(Facts(Direction.CREDIT, Kind.PAYMENT, "1234", "X", isOffset = true), AccountBook.EMPTY))
    }

    // ---- rule 5: not mine ----

    @Test fun notMineIsExcludedFromEverySummaryAndRestoredWhenSwitchedBack() {
        fun rows(b: AccountBook): List<TxnView> { id = 0; return listOf(
            v(2_000_00, Category.FOOD, "1234", b = b, merchant = "Swiggy"),
            v(5_000_00, Category.SHOPPING, "4444", b = b, merchant = "Amazon"),
            v(50_000_00, Category.INCOME, "4444", Direction.CREDIT, b = b, merchant = "Acme"),
        ) }
        val mine = book(acct("1234"), acct("4444", bank = "SBI"))
        val notMine = book(acct("1234"), acct("4444", bank = "SBI", mine = false))
        val s = Insights(zone).summary(rows(notMine), month)
        assertEquals(2_000_00, s.spentPaise)
        assertEquals(0L, s.incomePaise)
        assertEquals(1, s.txnCount)
        assertEquals(s.spentPaise, s.spentDrill.run(rows(notMine), zone).totalPaise)
        assertTrue(Insights(zone).insights(rows(notMine), month).none { it.title.contains("Amazon") })
        assertEquals(2_000_00, Patterns(zone).overview(rows(notMine), month, 1).let { it.totalSpentPaise })
        // Still listed under the account (drill-down of the account shows it, marked excluded).
        val acctDrill = TxnFilter.account("4444", "SBI ••4444").run(rows(notMine), zone)
        assertEquals(2, acctDrill.rows.size)
        assertEquals(0, acctDrill.countedCount)
        // Switched back: everything counts again.
        val back = Insights(zone).summary(rows(mine), month)
        assertEquals(7_000_00, back.spentPaise)
        assertEquals(50_000_00, back.incomePaise)
    }

    @Test fun notMineAccountsAndCardsLeaveBalancesNetWorthUpcomingAndReminders() {
        val obs = listOf(BalanceObservation(Source.SMS, "AD-HDFCBK", "1234", 1_00_000_00, ts(20)), BalanceObservation(Source.SMS, "AD-SBIINB", "4444", 50_000_00, ts(20)))
        val now = ts(22)
        val mine = Balances.compute(obs, now, book = book(acct("1234"), acct("4444", bank = "SBI")))
        assertEquals(1_50_000_00L, mine.netWorthPaise)
        val nm = Balances.compute(obs, now, book = book(acct("1234"), acct("4444", bank = "SBI", mine = false)))
        assertEquals(listOf("1234"), nm.accounts.map { it.last4 })
        assertEquals(1_00_000_00L, nm.netWorthPaise)

        val events = listOf(CardEvent(CardEventType.STATEMENT, "5678", "HDFC", 20_000_00, 1_000_00, java.time.LocalDate.of(2026, 12, 24), ts(10)))
        val b = book(acct("1234"), acct("5678", AccountType.CREDIT_CARD, mine = false))
        val snap = MoneySnapshot.of(emptyList(), events, obs.take(1), now, zone, book = b)
        assertTrue(snap.cards.isEmpty())
        assertTrue(snap.upcoming.none { it.isCard })
        assertEquals(1_00_000_00L, snap.balances.netWorthPaise)
        val snapMine = MoneySnapshot.of(emptyList(), events, obs.take(1), now, zone, book = book(acct("1234"), acct("5678", AccountType.CREDIT_CARD)))
        assertEquals(80_000_00L, snapMine.balances.netWorthPaise)
        assertTrue(snapMine.upcoming.any { it.isCard })
    }

    // ---- rule 6 and 7: linked cards, balances by type, how you paid ----

    @Test fun linkedDebitCardCountsUnderItsAccountOnce() {
        val b = book(acct("1234", nickname = "Salary"), acct("9999", AccountType.DEBIT_CARD, linkedTo = "acct:1234"))
        val obs = listOf(BalanceObservation(Source.SMS, "AD-HDFCBK", "1234", 40_000_00, ts(10)), BalanceObservation(Source.SMS, "AD-HDFCBK", "9999", 39_500_00, ts(11)))
        val bal = Balances.compute(obs, ts(12), book = b)
        assertEquals(listOf("1234"), bal.accounts.map { it.last4 })
        assertEquals(39_500_00, bal.bankTotalPaise)
        assertEquals("Salary", bal.accounts.single().name)
        id = 0
        val rows = listOf(v(500_00, Category.FOOD, "9999", b = b), v(700_00, Category.SHOPPING, "1234", b = b), v(100_00, Category.FOOD, "5555", b = b))
        val drill = bal.accounts.single().drill.run(rows, zone)
        assertEquals(setOf(1L, 2L), drill.rows.map { it.id }.toSet())
        // How you paid: by account display name, the card under its account.
        val s = Insights(zone).summary(rows, month)
        assertEquals(listOf<String?>("1234", "5555"), s.byAccount.map { it.first })
        assertEquals(1_200_00, s.byAccount.first().second)
        assertEquals("Salary", s.accountLabel("1234"))
        assertEquals(1_200_00, s.accountDrill("1234").run(rows, zone).totalPaise)
    }

    @Test fun unlinkedDebitCardDoesNotDoubleItsBanksBalance() {
        fun o(last4: String, paise: Long, day: Int, sender: String = "AD-HDFCBK") = BalanceObservation(Source.SMS, sender, last4, paise, ts(day))
        val b = book(acct("1234"), acct("9999", AccountType.DEBIT_CARD), acct("7777", AccountType.DEBIT_CARD, bank = "SBI"))
        val two = Balances.compute(listOf(o("1234", 1_12_450_00, 10), o("9999", 1_11_200_00, 11)), ts(12), book = b)
        assertEquals(listOf("1234"), two.accounts.map { it.last4 })
        assertEquals(1_12_450_00, two.bankTotalPaise)
        // The only sign of that bank's account: keep it.
        val only = Balances.compute(listOf(o("1234", 1_12_450_00, 10), o("7777", 5_000_00, 11, "VM-SBIINB")), ts(12), book = b)
        assertEquals(setOf("1234", "7777"), only.accounts.map { it.last4 }.toSet())
        // The account's own balance is too old to show: the card's stands in.
        val old = Balances.compute(listOf(BalanceObservation(Source.SMS, "AD-HDFCBK", "1234", 1_00, ts(10) - 90 * 86_400_000L), o("9999", 1_11_200_00, 11)), ts(12), book = b)
        assertEquals(listOf("9999"), old.accounts.map { it.last4 })
    }

    @Test fun balancesShowBankWalletAndMealButNotCardsOrLoans() {
        val b = book(acct("1234"), acct("5678", AccountType.CREDIT_CARD), acct("8888", AccountType.LOAN), acct("3333", AccountType.WALLET, bank = "Paytm"))
        val obs = listOf("1234", "5678", "8888", "3333").map { BalanceObservation(Source.SMS, "AD-HDFCBK", it, 1_000_00, ts(10)) }
        val bal = Balances.compute(obs, ts(12), book = b)
        assertEquals(listOf("1234"), bal.accounts.map { it.last4 })
        assertEquals(listOf("3333"), bal.mealCards.map { it.last4 })
        assertEquals(1_000_00, bal.bankTotalPaise)
    }

    // ---- matcher ----

    private fun rec(source: Source, amount: Long, dir: Direction, at: Long, acct: String?, who: String? = null) =
        ParsedRecord(source, "X", at, amount, dir, Kind.PAYMENT, Channel.UPI, null, acct, who, null, rawHashOf(source, "X", at, "$acct$who$dir"), "$who")
    private fun cand(id: Long, r: ParsedRecord, linked: Boolean = false) = Matcher.Candidate(id, r.amountPaise, r.direction, r.kind, r.timestamp, listOf(r), linked)

    @Test fun matcherMergesALinkedDebitCardSmsWithItsAccountsStatementRow() {
        val card = rec(Source.SMS, 1_250_00, Direction.DEBIT, ts(5, 13), "9999", "DMART")
        val row = rec(Source.STATEMENT, 1_250_00, Direction.DEBIT, ts(5, 0), "1234", "DMART")
        // Without the link the account numbers disagree: never the same payment.
        assertEquals(Decision.New, Matcher.decide(row, listOf(cand(1, card)), zone))
        val b = book(acct("1234"), acct("9999", AccountType.DEBIT_CARD, linkedTo = "acct:1234"))
        assertTrue(Matcher.decide(row, listOf(cand(1, card)), zone, b) is Decision.Merge)
    }

    @Test fun matcherLinksOwnTransfersAndAsksWhenASideIsNotMine() {
        val debit = rec(Source.SMS, 10_000_00, Direction.DEBIT, ts(5, 9), "1234", "SELF")
        val credit = rec(Source.SMS, 10_000_00, Direction.CREDIT, ts(5, 9, 1), "9876")
        assertEquals(Decision.Ask(1, Matcher.ASK, asTransfer = true), Matcher.decide(credit, listOf(cand(1, debit)), zone))
        assertEquals(Decision.Link(1, Matcher.LinkType.TRANSFER), Matcher.decide(credit, listOf(cand(1, debit)), zone, book(acct("1234"), acct("9876"))))
        assertEquals(Decision.Ask(1, Matcher.ASK, asTransfer = true), Matcher.decide(credit, listOf(cand(1, debit)), zone, book(acct("1234"), acct("9876", mine = false))))
        // Already one side of another transfer: not linked again.
        assertTrue(Matcher.decide(credit, listOf(cand(1, debit, linked = true)), zone, book(acct("1234"), acct("9876"))) !is Decision.Link)
    }

    // ---- statement import ----

    @Test fun statementAccountNumberIsFoundAndPreselected() {
        assertEquals("1234", StatementAccount.last4("HDFC BANK\nAccount No : XXXXXXXX1234\nStatement period 01/12/2026 to 24/12/2026"))
        assertEquals("1234", StatementAccount.last4("A/c No: 50100012341234 Branch: MG Road"))
        assertEquals("9876", StatementAccount.last4("Statement of account XXXXXX9876 for December"))
        assertEquals("4321", StatementAccount.last4("Account Number 0012 3456 4321\nDate Narration"))
        assertNull(StatementAccount.last4("Date Narration Withdrawal Deposit Balance\n01/12/26 UPI SWIGGY 450.00"))
        // Account numbers in transaction rows are not the statement's account.
        assertNull(StatementAccount.last4("Date,Narration,Debit,Credit\n01/12/26,NEFT TRANSFER TO XXXX9876,100.00,"))
        assertNull(StatementAccount.last4("01/12/2026 IMPS TO XXXXXX9876 5,000.00 12,000.00"))
        assertEquals("1234", StatementAccount.last4("Statement period 01/12/2026 to 24/12/2026\nAccount No: XXXX1234\nDate Description Amount\n02/12/2026 TO XXXX9876 100.00"))
        val choices = listOf(acct("1234"), acct("9876", bank = "SBI"))
        assertEquals("9876", StatementAccount.preselect("Account No: XXXX9876", choices)?.last4)
        assertNull(StatementAccount.preselect("Account No: XXXX5555", choices))
    }
}
