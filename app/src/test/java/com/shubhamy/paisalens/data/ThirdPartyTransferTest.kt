package com.shubhamy.paisalens.data

import com.shubhamy.paisalens.core.*
import com.shubhamy.paisalens.core.AccountRules.TransferEvidence
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.time.LocalDateTime
import java.time.ZoneId

/** Accounts spec 5a: third-party evidence blocks automatic own-transfer links and questions. */
class ThirdPartyTransferTest {
    private val zone = ZoneId.of("Asia/Kolkata")
    private fun ts(month: Int, d: Int, h: Int = 12, m: Int = 0) = LocalDateTime.of(2026, month, d, h, m).atZone(zone).toInstant().toEpochMilli()
    private fun ts(d: Int, h: Int = 12) = ts(6, d, h)

    private val dao = FakeTxnDao()
    private val repo = Repository(dao, DirectTx, zone) { ts(28) }

    /** A statement row on [acct]; the counterparty as the importer reads it from [desc]. */
    private fun row(desc: String, paise: Long, dir: Direction, at: Long, acct: String, ref: String? = null, file: String = "stmt-$acct.csv") =
        StatementImporter.record(file, desc, paise, dir, at, ref, acct, null, "$desc $acct")

    private fun sms(sender: String, body: String, at: Long) = (SmsParser.parse(sender, body, at) as SmsParser.Result.Parsed).record

    private fun transfers() = dao.txns.values.count { it.category == Category.TRANSFER }
    private fun linked() = dao.txns.values.count { it.transferPeerId != null }
    private fun questions() = dao.reviews.values.count { !it.resolved && it.asTransfer }
    private fun on(acct: String, paise: Long) = dao.txns.values.single { it.accountLast4 == acct && it.amountPaise == paise }

    private val fromAnkit get() = row("Received from ANKIT TIWARI", 500_00, Direction.CREDIT, ts(5), "1111")
    private val toNiraj get() = row("Paid to NIRAJ YADAV", 500_00, Direction.DEBIT, ts(5), "2222")

    @Test fun receivedFromOneAndPaidToAnotherIsNotATransfer() = runBlocking {
        repo.ingestAll(listOf(fromAnkit, toNiraj))
        assertEquals(2, dao.txns.size)
        assertEquals(0, linked()); assertEquals(0, questions()); assertEquals(0, transfers())
    }

    @Test fun liveSmsNamingSomebodyIsNeitherLinkedNorAsked() = runBlocking {
        repo.ingest(sms("AD-HDFCBK", "Sent Rs.10000.00 From HDFC Bank A/C *1234 To NIRAJ YADAV On 05/06/26 Ref 436512340010", ts(5, 9)))
        repo.ingest(sms("AD-SBIINB", "Rs.10,000.00 credited to A/c XX9876 on 05-06-26 by IMPS", ts(5, 9)))
        assertEquals(2, dao.txns.size)
        assertEquals(0, linked()); assertEquals(0, questions())
        // Not even when the other account is marked not mine (where the matcher would only ask).
        repo.saveAccount(AccountSetting("acct:9876", "9876", "SBI", null, null, mine = false))
        assertEquals(0, questions())
    }

    @Test fun plainBankSmsWithNoNamesLinksAsBefore() = runBlocking {
        repo.ingest(sms("AD-HDFCBK", "Rs.10,000.00 debited from A/c XX1234 on 05-06-26 by IMPS", ts(5, 9)))
        repo.ingest(sms("AD-SBIINB", "Rs.10,000.00 credited to A/c XX9876 on 05-06-26 by IMPS", ts(5, 9)))
        assertEquals(2, linked()); assertEquals(2, transfers())
    }

    @Test fun addingYourOwnNameAsASelfIdLinksThePairAndItIsNeverSuggestedFromStrangers() = runBlocking {
        repo.ingestAll(listOf(
            row("Paid to SHUBHAM YADAV", 700_00, Direction.DEBIT, ts(5), "1111"),
            row("Received from SHUBHAM YADAV", 700_00, Direction.CREDIT, ts(5), "2222"),
        ))
        // Not yet known to be the user's name: somebody called that.
        assertEquals(0, linked())
        repo.addSelfId("Shubham Yadav", SelfIdKind.NAME)
        assertEquals(2, linked()); assertEquals(2, transfers())
    }

    @Test fun selfTransferRowAndMatchingCreditAreLinked() = runBlocking {
        repo.ingestAll(listOf(
            row("Self transfer to Kotak XX2222", 900_00, Direction.DEBIT, ts(5), "1111"),
            row("Received from ASHA SINGH", 900_00, Direction.CREDIT, ts(5), "2222"),
        ))
        assertEquals(2, linked()); assertEquals(2, transfers())
    }

    @Test fun aCreditThatSaysWhichAccountItCameFromStillLinks() = runBlocking {
        repo.ingestAll(listOf(
            sms("AD-HDFCBK", "Rs.10,000.00 debited from A/c XX1111 on 05-06-26 by IMPS", ts(5, 9)),
            row("IMPS FROM A/C XX1111", 10_000_00, Direction.CREDIT, ts(5), "2222"),
        ))
        assertEquals(2, linked()); assertEquals(2, transfers())
    }

    @Test fun aUpiIdAtTheWalletsBankIsSomebodyNotTheWallet() = runBlocking {
        repo.saveAccount(AccountSetting("acct:3333", "3333", "Paytm", AccountType.WALLET, null))
        repo.ingestAll(listOf(
            row("Paid to niraj@paytm", 300_00, Direction.DEBIT, ts(5), "1111"),
            row("Money added", 300_00, Direction.CREDIT, ts(5), "3333"),
        ))
        assertEquals(0, linked())
    }

    @Test fun evidenceOfOneSide() = runBlocking {
        repo.ingestAll(listOf(fromAnkit, toNiraj))
        val book = repo.loadBook()
        fun of(vararg counterparties: String, narration: String = "") =
            AccountRules.transferEvidence(counterparties.toList(), listOfNotNull(narration.takeIf { it.isNotEmpty() }), "1111", "2222", book)
        assertEquals(TransferEvidence.THIRD_PARTY, of("NIRAJ YADAV"))
        assertEquals(TransferEvidence.THIRD_PARTY, of("dmart@ybl"))
        assertEquals(TransferEvidence.THIRD_PARTY, of("Policy Insurance Brokers"))
        for (nobody in listOf("State Bank of India", "HDFC Bank", "Kotak Mahindra Bank XXXXXXXX9999", "IMPS TRANSFER FROM A/c 1234", "NEFT TRF BY SELF", "XX9999", "UPI/FT/436512"))
            assertEquals(nobody, TransferEvidence.NONE, of(nobody))
        assertEquals(TransferEvidence.NONE, of())
        assertEquals(TransferEvidence.OWN_ACCOUNT, of("XX2222"))
        assertEquals(TransferEvidence.OWN_ACCOUNT, of("Self transfer to Kotak Mahindra Bank XX2222"))
        assertEquals(TransferEvidence.OWN_ACCOUNT, of("NIRAJ YADAV", narration = "IMPS transfer to A/c XX2222"))
        // The row's own account in its text says nothing about the other side.
        assertEquals(TransferEvidence.THIRD_PARTY, of("NIRAJ YADAV", narration = "Paid to NIRAJ YADAV by Kotak XX1111"))
    }

    // ---- the Google Pay fixture ----

    private fun fixture(name: String): String {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "testdata/$name").exists()) dir = dir.parentFile
        return File(dir!!, "testdata/$name").readText()
    }

    private fun gpay() = PdfStatementParser.parse("gpay.pdf", fixture("gpay-statement.txt"), null, zone).records

    @Test fun googlePayRowsNextToCounterpartAmountsGiveNoAutomaticTransfer() = runBlocking {
        repo.ingestAll(gpay() + listOf(
            // Same amounts, same days, the other direction, on the user's other account.
            row("Received from ANKIT TIWARI", 2_000_00, Direction.CREDIT, ts(2), "2222", file = "kotak.csv"),
            row("Paid to NIRAJ YADAV", 5_000_00, Direction.DEBIT, ts(5), "1111", file = "sbi.csv"),
            row("Received from ANKIT TIWARI", 450_50, Direction.CREDIT, ts(21), "1111", file = "sbi.csv"),
        ))
        assertEquals(7, dao.txns.size)
        assertEquals(0, linked()); assertEquals(0, questions())
        // The statement's own "Self transfer to … 2222" is still a transfer by itself; nothing else is.
        assertEquals(listOf(10_000_00L), dao.txns.values.filter { it.category == Category.TRANSFER }.map { it.amountPaise })
        assertTrue(SelfIdSuggestions.suggest(dao.txns.values.map { SelfIdSuggestions.Side(it.id, it.direction, listOfNotNull(it.counterparty), it.transferPeerId) }, emptyList()).isEmpty())
    }

    @Test fun googlePaySelfTransferLinksToItsCredit() = runBlocking {
        repo.ingestAll(gpay() + row("Received from SHUBHAM", 10_000_00, Direction.CREDIT, ts(10), "2222", file = "kotak.csv"))
        assertEquals(2, linked())
        assertTrue(dao.txns.values.filter { it.amountPaise == 10_000_00L }.all { it.transferPeerId != null && it.category == Category.TRANSFER })
    }

    // ---- the upgrade recompute ----

    /** A link as the old rule made it (the current one would not). */
    private suspend fun oldLink(a: TxnEntity, b: TxnEntity) {
        dao.update(a.copy(transferPeerId = b.id, category = if (a.categoryLocked) a.category else Category.TRANSFER))
        dao.update(b.copy(transferPeerId = a.id, category = if (b.categoryLocked) b.category else Category.TRANSFER))
    }

    @Test fun recomputeRemovesWrongAutomaticLinksAndKeepsConfirmedOnes() = runBlocking {
        repo.ingestAll(listOf(
            fromAnkit, toNiraj,
            row("Received from ASHA SINGH", 600_00, Direction.CREDIT, ts(7), "1111"),
            row("Paid to RAVI KUMAR", 600_00, Direction.DEBIT, ts(7), "2222"),
            // Shared reference number: the bank says it is one movement.
            row("Paid to RAVI KUMAR", 800_00, Direction.DEBIT, ts(9), "1111", ref = "436512340099"),
            row("Received from RAVI KUMAR", 800_00, Direction.CREDIT, ts(9), "2222", ref = "436512340099"),
        ))
        val categories = dao.txns.values.associate { it.id to it.category }
        oldLink(on("1111", 500_00), on("2222", 500_00))
        // The second pair the user confirmed themselves.
        oldLink(on("1111", 600_00), on("2222", 600_00))
        dao.insertReview(ReviewEntity(txnId = on("2222", 600_00).id, otherTxnId = on("1111", 600_00).id, asTransfer = true, score = 50, resolved = true))
        val locked = on("2222", 500_00)
        dao.update(locked.copy(category = Category.RENT, categoryLocked = true))
        assertEquals(6, linked())
        assertTrue(repo.explain(on("1111", 500_00).id).any { "transfer between your accounts" in it.text })

        repo.recomputeAccounts()

        val wrong = on("1111", 500_00)
        assertNull(wrong.transferPeerId); assertEquals(categories[wrong.id], wrong.category)
        assertNull(on("2222", 500_00).transferPeerId); assertEquals(Category.RENT, on("2222", 500_00).category)
        assertNotNull(on("1111", 600_00).transferPeerId); assertNotNull(on("2222", 600_00).transferPeerId)
        assertNotNull(on("1111", 800_00).transferPeerId); assertNotNull(on("2222", 800_00).transferPeerId)
        assertEquals(0, questions())
        assertTrue(repo.explain(wrong.id).none { "transfer" in it.text.lowercase() })
        assertEquals(0, repo.recomputeAccounts())
    }

    @Test fun recomputeDeletesAnOpenQuestionItWouldNoLongerAsk() = runBlocking {
        repo.ingestAll(listOf(fromAnkit, toNiraj))
        val (a, b) = dao.txns.keys.toList()
        dao.insertReview(ReviewEntity(txnId = b, otherTxnId = a, asTransfer = true, score = 50))
        repo.recomputeAccounts()
        assertTrue(dao.reviews.isEmpty())
    }

    @Test fun aMergedCopyThatNamesSomebodyElseUndoesTheLink() = runBlocking {
        repo.ingest(sms("AD-HDFCBK", "Rs.10,000.00 debited from A/c XX1234 on 05-06-26 by IMPS", ts(5, 9)))
        repo.ingest(sms("AD-SBIINB", "Rs.10,000.00 credited to A/c XX9876 on 05-06-26 by IMPS", ts(5, 9)))
        assertEquals(2, linked())
        val copy = ParsedRecord(Source.NOTIFICATION, "net.example.upi", ts(5, 9), 10_000_00, Direction.DEBIT, Kind.PAYMENT, Channel.UPI, null, "1234", "NIRAJ YADAV", null,
            rawHashOf(Source.NOTIFICATION, "upi", ts(5, 9), "n"), "Paid to NIRAJ YADAV")
        assertEquals(Repository.Outcome.MERGED, repo.ingest(copy))
        assertEquals(0, linked()); assertEquals(0, questions())
    }
}
