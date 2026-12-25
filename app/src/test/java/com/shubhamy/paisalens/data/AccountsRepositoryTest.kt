package com.shubhamy.paisalens.data

import com.shubhamy.paisalens.core.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.YearMonth
import java.time.ZoneId

/** Section 5 of the accounts spec end to end: ingest + recompute over the real repository code (in-memory DAO). */
class AccountsRepositoryTest {
    private val zone = ZoneId.systemDefault()
    private fun ts(d: Int, h: Int = 12, m: Int = 0) = LocalDateTime.of(2026, 12, d, h, m).atZone(zone).toInstant().toEpochMilli()
    private val month = YearMonth.of(2026, 12)

    private val dao = FakeTxnDao()
    private val repo = Repository(dao, DirectTx) { ts(25) }

    private fun sms(sender: String, body: String, at: Long) = (SmsParser.parse(sender, body, at) as SmsParser.Result.Parsed).record
    private fun row(desc: String, paise: Long, dir: Direction, at: Long, acct: String, ref: String? = null) =
        StatementImporter.record("stmt.csv", desc, paise, dir, at, ref, acct, null, "$desc|$paise|$dir|$at")

    private suspend fun views() = repo.loadBook().let { b -> dao.all().map { it.toView(b) } }
    private suspend fun spent() = Insights(zone).summary(views(), month).spentPaise
    private fun byCp(cp: String) = dao.txns.values.single { it.counterparty?.contains(cp, true) == true }

    private val cardSpend = "Spent Rs.10000 On HDFC Bank Card 5678 At AMAZON On 2026-12-05:10:15:00 Bal Rs.2,50,000"
    private val cardPaid = "Payment of Rs.10,000.00 has been received towards your HDFC Bank Credit Card XX5678. Thank you."

    private suspend fun cardStatement() {
        repo.addCardEvent(CardEvent(CardEventType.STATEMENT, "5678", "HDFC", 10_000_00L, 500_00L, LocalDate.of(2026, 12, 20), ts(3)), "AD-HDFCBK", "statement 5678")
    }

    private suspend fun cardsPaid() = repo.loadBook().let { b ->
        Cards.summaries(dao.cardEvents().map { it.toEvent() }, views(), ts(25), zone, AccountRules.cardPayments(dao.cardBillRaws().map { it.toRow() }, b))
    }.single { it.last4 == "5678" }

    // ---- rule 2: ₹10,000 card spend + ₹10,000 bill payment = ₹10,000 spent ----

    @Test fun cardBillNotDoubleCounted_bankDebitNamesTheCard() = runBlocking {
        cardStatement()
        repo.ingestAll(listOf(sms("BZ-HDFCBK", cardSpend, ts(5, 10)),
            sms("AD-HDFCBK", "Sent Rs.10000.00 From HDFC Bank A/C *1234 To HDFC CC XX5678 On 15/12/26 Ref 436512340001", ts(15, 9))))
        assertEquals(10_000_00L, spent())
        assertEquals(Category.CARD_BILL, dao.txns.values.single { it.accountLast4 == "1234" }.category)
        // The SMS names no payee, only the card's number: still counted toward that card's statement.
        assertEquals(CardPayState.PAID, cardsPaid().state)
    }

    @Test fun cardPurchaseSmsNamingTheBankIsNeverABillPayment() = runBlocking {
        cardStatement()
        // 9999 is an HDFC debit card guessed as savings, and the user has an HDFC credit card: "HDFC Bank Card" must not make it a bill.
        repo.ingestAll(listOf(sms("BZ-HDFCBK", "Spent Rs.500 On HDFC Bank Card 9999 At AMAZON On 2026-12-05:10:15:00 Bal Rs.40,000", ts(5, 10))))
        assertEquals(Category.SHOPPING, dao.txns.values.single().category)
        assertEquals(500_00L, spent())
    }

    // smarter-duplicates: linking no longer asks by itself (iOS never did); "Check for duplicates" does.
    @Test fun linkingACardAfterBothRowsAreStoredAsksToCombineThemOnceChecked() = runBlocking {
        repo.ingestAll(listOf(sms("VM-HDFCBK", "Rs.1250.00 spent on your HDFC Bank Debit Card XX9999 at DMART on 05-12-26. Avl bal Rs.40,000", ts(5, 13)),
            row("POS 409999XXXXXX9999 DMART", 1_250_00L, Direction.DEBIT, ts(5, 0), "1234")))
        assertEquals(2, dao.txns.size)
        repo.saveAccount(AccountSetting("acct:9999", "9999", "HDFC", AccountType.DEBIT_CARD, null, linkedTo = "acct:1234"))
        assertTrue(dao.reviews.isEmpty())
        assertEquals(1, repo.findDuplicates().found)
        val q = dao.reviews.values.single { !it.resolved && !it.asTransfer }
        repo.resolveReview(q, accept = true)
        assertEquals(1, dao.txns.size)
        assertEquals(1_250_00L, spent())
    }

    @Test fun reimportingAStatementWithAnAccountDoesNotDoubleRowsImportedWithout() = runBlocking {
        repo.ingestAll(listOf(row("UPI/SWIGGY/123", 450_00L, Direction.DEBIT, ts(5, 0), acct = "").let { it.copy(accountLast4 = null,
            rawHash = rawHashOf(Source.STATEMENT, "", it.timestamp, it.raw.lowercase())) }))
        val again = repo.ingestAll(listOf(row("UPI/SWIGGY/123", 450_00L, Direction.DEBIT, ts(5, 0), "1234")))
        assertEquals(1, again[Repository.Outcome.DUPLICATE])
        assertEquals(1, dao.txns.size)
    }

    @Test fun cardLinkedToANotMineAccountIsNotMineToo() = runBlocking {
        repo.ingestAll(listOf(sms("VM-HDFCBK", "Rs.1250.00 spent on your HDFC Bank Debit Card XX9999 at DMART on 05-12-26. Avl bal Rs.40,000", ts(5, 13))))
        repo.saveAccount(AccountSetting("acct:9999", "9999", "HDFC", AccountType.DEBIT_CARD, null, linkedTo = "acct:4444"))
        repo.saveAccount(AccountSetting("acct:4444", "4444", "SBI", null, "Mom's account", mine = false))
        assertEquals(0L, spent())
    }

    @Test fun cardBillNotDoubleCounted_amountAndDateMatchTheCardsPayment() = runBlocking {
        cardStatement()
        repo.ingestAll(listOf(sms("BZ-HDFCBK", cardSpend, ts(5, 10)),
            row("NEFT DR ONLINE PAYMENT 0001", 10_000_00L, Direction.DEBIT, ts(15, 0), "1234"),
            sms("AD-HDFCBK", cardPaid, ts(16, 11)),
            // A balance SMS so 1234 is known as an HDFC savings account.
            sms("VM-HDFCBK", "Rs.500.00 debited from A/c XX1234 on 10-12-26 to VPA dmart@ybl (UPI Ref No 436512349999). Avl Bal Rs.1,12,450.75", ts(10, 19))))
        val bank = dao.txns.values.single { it.accountLast4 == "1234" && it.amountPaise == 10_000_00L }
        val card = dao.txns.values.single { it.accountLast4 == "5678" && it.direction == Direction.CREDIT }
        assertEquals(card.id, bank.transferPeerId)
        assertEquals(Category.CARD_BILL, bank.category)
        assertEquals(Category.CARD_BILL, card.category)
        assertEquals(10_000_00L + 500_00L, spent())
        assertEquals(0L, Insights(zone).summary(views(), month).incomePaise)
        assertEquals(CardPayState.PAID, cardsPaid().state)
    }

    @Test fun cardBillNotDoubleCounted_sharedReference() = runBlocking {
        cardStatement()
        val cardCredit = ParsedRecord(Source.NOTIFICATION, "com.cred", ts(15, 9, 5), 10_000_00L, Direction.CREDIT, Kind.PAYMENT, Channel.UPI,
            "436512340002", "5678", null, null, rawHashOf(Source.NOTIFICATION, "cred", ts(15, 9, 5), "x"), "Credit card bill paid")
        repo.ingestAll(listOf(sms("BZ-HDFCBK", cardSpend, ts(5, 10)),
            sms("AD-HDFCBK", "Sent Rs.10000.00 From HDFC Bank A/C *1234 To ONLINE PAYMENT On 15/12/26 Ref 436512340002", ts(15, 9)), cardCredit))
        assertEquals(10_000_00L, spent())
        assertTrue(dao.txns.values.filter { it.amountPaise == 10_000_00L && it.accountLast4 != "5678" || it.direction == Direction.CREDIT }.all { it.category == Category.CARD_BILL })
    }

    @Test fun cardBillNotDoubleCounted_bankDebitOnly() = runBlocking {
        cardStatement()
        repo.ingestAll(listOf(sms("BZ-HDFCBK", cardSpend, ts(5, 10)), row("IB BILLPAY DR-HDFCXX5678", 10_000_00L, Direction.DEBIT, ts(15, 0), "1234")))
        assertEquals(10_000_00L, spent())
        assertEquals(CardPayState.PAID, cardsPaid().state)
    }

    @Test fun cardBillNotDoubleCounted_cardCreditOnly() = runBlocking {
        cardStatement()
        repo.ingestAll(listOf(sms("BZ-HDFCBK", cardSpend, ts(5, 10)), sms("AD-HDFCBK", cardPaid, ts(16, 11))))
        assertEquals(10_000_00L, spent())
        assertEquals(0L, Insights(zone).summary(views(), month).incomePaise)
        assertEquals(CardPayState.PAID, cardsPaid().state)
    }

    // ---- rule 1: own transfers ----

    private val toSavings = "Sent Rs.10000.00 From HDFC Bank A/C *1234 To MY SAVINGS On 05/12/26 Ref 436512340010"
    private val intoSbi = "Rs.10,000.00 credited to A/c XX9876 on 05-12-26 by IMPS"

    @Test fun ownTransferIsLinkedAutomaticallyAndNotMineUndoesItReversibly() = runBlocking {
        repo.ingest(sms("AD-HDFCBK", toSavings, ts(5, 9)))
        assertEquals(Repository.Outcome.LINKED, repo.ingest(sms("AD-SBIINB", intoSbi, ts(5, 9, 2))))
        assertTrue(dao.txns.values.all { it.transferPeerId != null && it.category == Category.TRANSFER })
        assertEquals(0L, spent())
        assertTrue(dao.reviews.isEmpty())
        val before = dao.txns.values.toList()

        // SBI ••9876 is Mom's account: the debit is money sent to a person again, and the question comes back.
        val n = repo.saveAccount(AccountSetting("acct:9876", "9876", "SBI", null, "Mom's account", mine = false))
        assertEquals(2, n)
        val debit = dao.txns.values.single { it.direction == Direction.DEBIT }
        assertNull(debit.transferPeerId)
        assertNotEquals(Category.TRANSFER, debit.category)
        assertEquals(10_000_00L, spent())
        assertEquals(1, dao.reviews.values.count { !it.resolved && it.asTransfer })
        // The credit is still listed under the account, marked as not counted.
        val credit = views().single { it.direction == Direction.CREDIT }
        assertTrue(credit.notMine)
        assertFalse(credit.counts)

        // Back to mine: identical rows, question gone.
        repo.saveAccount(AccountSetting("acct:9876", "9876", "SBI", null, "Mom's account", mine = true))
        assertEquals(before.sortedBy { it.id }, dao.txns.values.sortedBy { it.id })
        assertTrue(dao.reviews.values.none { !it.resolved })
        assertEquals(0, repo.recomputeAccounts())
    }

    @Test fun recomputeIsIdempotentAndIngestEqualsIngestThenRecompute() = runBlocking {
        cardStatement()
        val records = listOf(sms("BZ-HDFCBK", cardSpend, ts(5, 10)), sms("AD-HDFCBK", toSavings, ts(5, 9)), sms("AD-SBIINB", intoSbi, ts(5, 9, 2)),
            row("NEFT DR ONLINE PAYMENT 0001", 10_000_00L, Direction.DEBIT, ts(15, 0), "1234"), sms("AD-HDFCBK", cardPaid, ts(16, 11)),
            sms("VM-PLUXEE", "Rs. 240.00 spent from Pluxee Meal wallet, card ending 7777 at CAFE XYZ on 22-12-2026 13:05. Avl bal Rs. 1,960.00", ts(22, 13)))
        repo.ingestAll(records)
        assertEquals(0, repo.recomputeAccounts())
        assertEquals(0, repo.recomputeAccounts())

        val dao2 = FakeTxnDao(); val repo2 = Repository(dao2, DirectTx) { ts(25) }
        repo2.addCardEvent(CardEvent(CardEventType.STATEMENT, "5678", "HDFC", 10_000_00L, 500_00L, LocalDate.of(2026, 12, 20), ts(3)), "AD-HDFCBK", "statement 5678")
        for (r in records.sortedBy { it.timestamp }) repo2.ingest(r)
        repo2.recomputeAccounts()
        fun shape(d: FakeTxnDao) = d.txns.values.sortedBy { it.timestamp }.map { Triple(it.amountPaise, it.category, it.transferPeerId != null) }
        assertEquals(shape(dao), shape(dao2))
        // The meal-card spend is Food.
        assertEquals(Category.FOOD, dao.txns.values.single { it.accountLast4 == "7777" }.category)
    }

    @Test fun rejectedTransferQuestionStaysUnlinked() = runBlocking {
        // A not-mine account first, so the pair is asked about, then the user says no.
        repo.ingest(sms("AD-HDFCBK", toSavings, ts(5, 9)))
        repo.saveAccount(AccountSetting("acct:9876", "9876", "SBI", null, null, mine = false))
        repo.ingest(sms("AD-SBIINB", intoSbi, ts(5, 9, 2)))
        val q = dao.reviews.values.single { it.asTransfer }
        repo.resolveReview(q, accept = false)
        repo.saveAccount(AccountSetting("acct:9876", "9876", "SBI", null, null, mine = true))
        assertTrue(dao.txns.values.all { it.transferPeerId == null })
    }

    // ---- section 2: self IDs ----

    @Test fun selfNameMakesATransferAndRemovingItUndoesIt_lockedNotesAndExclusionsUntouched() = runBlocking {
        repo.ingestAll(listOf(
            sms("AD-HDFCBK", "Sent Rs.5000.00 From HDFC Bank A/C *1234 To Shubham Yadav On 05/12/26 Ref 436512340020", ts(5, 9)),
            sms("AD-HDFCBK", "Sent Rs.700.00 From HDFC Bank A/C *1234 To Shubham Yadav On 06/12/26 Ref 436512340021", ts(6, 9)),
            sms("AD-HDFCBK", "Sent Rs.300.00 From HDFC Bank A/C *1234 To Shubham Yadav On 07/12/26 Ref 436512340022", ts(7, 9)),
        ))
        val locked = dao.txns.values.single { it.amountPaise == 700_00L }
        repo.setCategory(locked.id, Category.RENT, applyToMerchant = false)
        val noted = dao.txns.values.single { it.amountPaise == 300_00L }
        repo.setNote(noted.id, "dinner"); repo.setExcluded(noted.id, true)
        val before = dao.txns.values.sortedBy { it.id }

        val n = repo.addSelfId("  shubham yadav ", SelfIdKind.NAME)
        assertEquals(listOf("SHUBHAM YADAV"), dao.selfIdRows.keys.toList())
        assertEquals(2, n)
        assertEquals(Category.TRANSFER, dao.txns.values.single { it.amountPaise == 5_000_00L }.category)
        assertEquals(Category.RENT, dao.txns[locked.id]!!.category)
        assertEquals(Category.TRANSFER, dao.txns[noted.id]!!.category)
        assertEquals("dinner", dao.txns[noted.id]!!.note)
        assertTrue(dao.txns[noted.id]!!.excluded)

        repo.removeSelfId("SHUBHAM YADAV")
        assertEquals(before, dao.txns.values.sortedBy { it.id })
    }

    @Test fun selfVpaOnACreditIsNotIncome() = runBlocking {
        repo.ingest(ParsedRecord(Source.NOTIFICATION, "com.phonepe", ts(5, 9), 2_000_00L, Direction.CREDIT, Kind.PAYMENT, Channel.UPI, null, "1234",
            "shubham@okhdfc", null, rawHashOf(Source.NOTIFICATION, "p", ts(5, 9), "x"), "Received from shubham@okhdfc"))
        assertEquals(Category.INCOME, dao.txns.values.single().category)
        repo.addSelfId("Shubham@OKHDFC", SelfIdKind.VPA)
        assertEquals(Category.TRANSFER, dao.txns.values.single().category)
        assertEquals(0L, Insights(zone).summary(views(), month).incomePaise)
    }

    // ---- rules 3, 4, 6 ----

    @Test fun walletTopUpIsATransferAndWalletSpendsCount() = runBlocking {
        repo.saveAccount(AccountSetting("acct:3333", "3333", "Paytm", AccountType.WALLET, "Paytm wallet"))
        repo.ingestAll(listOf(
            row("UPI ADD MONEY PAYTM", 2_000_00L, Direction.DEBIT, ts(8, 0), "1234"),
            ParsedRecord(Source.NOTIFICATION, "net.one97.paytm", ts(8, 10), 2_000_00L, Direction.CREDIT, Kind.PAYMENT, Channel.WALLET, null, "3333", null, null,
                rawHashOf(Source.NOTIFICATION, "paytm", ts(8, 10), "a"), "Rs 2000 added to wallet"),
            ParsedRecord(Source.NOTIFICATION, "net.one97.paytm", ts(9, 10), 300_00L, Direction.DEBIT, Kind.PAYMENT, Channel.WALLET, null, "3333", "SWIGGY", null,
                rawHashOf(Source.NOTIFICATION, "paytm", ts(9, 10), "b"), "Paid Rs 300 to SWIGGY"),
        ))
        assertEquals(setOf(Category.WALLET), dao.txns.values.filter { it.amountPaise == 2_000_00L }.map { it.category }.toSet())
        assertTrue(dao.txns.values.filter { it.amountPaise == 2_000_00L }.all { it.transferPeerId != null })
        assertEquals(300_00L, spent())
    }

    @Test fun loanEmiIsSpendingInEmiAndTheLoanSideIsNotIncome() = runBlocking {
        repo.saveAccount(AccountSetting("acct:8888", "8888", "Bajaj Finance", AccountType.LOAN, "Car loan"))
        repo.ingestAll(listOf(row("ACH D- BAJAJ FIN EMI XXXX8888", 15_000_00L, Direction.DEBIT, ts(5, 0), "1234"),
            row("EMI RECEIVED THANK YOU", 15_000_00L, Direction.CREDIT, ts(5, 0), "8888")))
        val debit = dao.txns.values.single { it.direction == Direction.DEBIT }
        assertEquals(Category.EMI, debit.category)
        assertEquals(Category.TRANSFER, dao.txns.values.single { it.direction == Direction.CREDIT }.category)
        val s = Insights(zone).summary(views(), month)
        assertEquals(15_000_00L, s.spentPaise)
        assertEquals(0L, s.incomePaise)
    }

    @Test fun linkedDebitCardSmsMergesWithTheAccountsStatementRow() = runBlocking {
        val cardSms = "Rs.1250.00 spent on your HDFC Bank Debit Card XX9999 at DMART on 05-12-26. Avl bal Rs.40,000"
        repo.ingest(sms("VM-HDFCBK", cardSms, ts(5, 13)))
        assertEquals(AccountType.DEBIT_CARD, repo.loadBook().type("9999"))
        repo.saveAccount(AccountSetting("acct:9999", "9999", "HDFC", AccountType.DEBIT_CARD, null, linkedTo = "acct:1234"))
        repo.ingestAll(listOf(row("POS 409999XXXXXX9999 DMART", 1_250_00L, Direction.DEBIT, ts(5, 0), "1234")))
        assertEquals(1, dao.txns.size)
        assertEquals(2, dao.recs.size)
        assertEquals(1_250_00L, spent())
    }

    // ---- rule 8: recompute on a large fixture ----

    @Test fun recomputeOnFiveThousandTransactionsIsFastAndChangesOnlyWhatItShould() = runBlocking {
        // A credit card and self IDs so every rule path runs.
        cardStatement()
        repo.addSelfId("A SHARMA", SelfIdKind.NAME); repo.addSelfId("a.sharma@okaxis", SelfIdKind.VPA)
        val rows = mutableListOf<ParsedRecord>()
        for (i in 0 until 5_000) {
            val d = 1 + i % 24
            val at = ts(d, 8 + i % 12, i % 60)
            rows += if (i % 10 == 0) row("NEFT TRANSFER TO XXXX9876 SELF $i", (100 + i).toLong() * 100, Direction.DEBIT, at, "1234")
                else row("UPI/SHOP$i/PAYMENT", (100 + i).toLong() * 100, if (i % 7 == 0) Direction.CREDIT else Direction.DEBIT, at, if (i % 3 == 0) "9876" else "1234")
        }
        repo.ingestAll(rows)
        assertEquals(5_000, dao.txns.size)
        val t0 = System.nanoTime()
        val n = repo.saveAccount(AccountSetting("acct:9876", "9876", "SBI", null, null, mine = false))
        val ms = (System.nanoTime() - t0) / 1_000_000
        println("recompute over 5000 txns (in-memory DAO): $ms ms, $n changed")
        // The "TRANSFER TO XXXX9876" debits are spending again, and every row on ••9876 stops counting.
        assertEquals(500 + dao.txns.values.count { it.accountLast4 == "9876" }, n)
        assertTrue("took $ms ms", ms < 3_000)
        assertEquals(n, repo.saveAccount(AccountSetting("acct:9876", "9876", "SBI", null, null, mine = true)))
    }
}
