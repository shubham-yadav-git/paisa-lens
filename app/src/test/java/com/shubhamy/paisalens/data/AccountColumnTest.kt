package com.shubhamy.paisalens.data

import com.shubhamy.paisalens.core.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.time.ZoneId

/** PhonePe CSV exports name the row's own account in a column: it is read, and never taken for a transfer. */
class AccountColumnTest {
    private val zone = ZoneId.of("Asia/Kolkata")
    private val dao = FakeTxnDao()
    private val repo = Repository(dao, DirectTx, zone) { 1_000L }

    private val csv = """
        Date,Time,Transaction Details,Transaction ID,UTR No.,Type,Account,Amount
        2026-11-02,	20:21,Paid to SOME NAME,T2611022021000000000001,612345678901,Debit,XXXXXXXX1111,450.00
        2026-11-03,	09:05,Received from OTHER PERSON,T2611030905000000000002,612345678902,Credit,XXXXXXXX2222,1200.00
        2026-11-04,	18:40,Paid to CORNER STORE,T2611041840000000000003,612345678903,Debit,XXXXXXXX2222,99.00
        2026-11-05,	11:15,Received from SOME NAME,T2611051115000000000004,612345678904,Credit,XXXXXXXX1111,300.00
    """.trimIndent()

    private fun parse(content: String = csv, picked: String? = null) = StatementImporter.import("phonepe.csv", content, picked, zone).records

    private suspend fun accounts() {
        for (l4 in listOf("1111", "2222")) repo.saveAccount(AccountSetting("acct:$l4", l4, "SBI", AccountType.SAVINGS, null))
    }

    @Test fun eachRowTakesItsAccountFromTheColumnOverThePickedOne() {
        for (picked in listOf(null, "9999")) assertEquals(listOf("1111", "2222", "2222", "1111"), parse(picked = picked).map { it.accountLast4 })
        // Found by its cells when the header doesn't say "Account".
        assertEquals(listOf("1111", "2222", "2222", "1111"), parse(csv.replace("Type,Account,", "Type,Bank,")).map { it.accountLast4 })
        assertTrue(parse().first().raw.contains("Debit,XXXXXXXX1111,450.00"))
    }

    @Test fun aColumnPerDirectionIsReadByDirection() {
        val both = """
            Date,Description,Type,Debited from,Credited to,Amount
            2026-11-02,Paid to SOME NAME,Debit,XXXXXXXX1111,XXXXXXXX7777,450.00
            2026-11-03,Received from OTHER PERSON,Credit,XXXXXXXX8888,XXXXXXXX2222,120.00
        """.trimIndent()
        assertEquals(listOf("1111", "2222"), parse(both).map { it.accountLast4 })
    }

    @Test fun importingThemGivesNoTransfers() = runBlocking {
        accounts()
        repo.ingestAll(parse())
        assertEquals(4, dao.txns.size)
        assertTrue(dao.txns.values.none { it.category == Category.TRANSFER || it.transferPeerId != null })
        assertTrue(dao.reviews.isEmpty())
    }

    @Test fun recomputeDropsTransferFromRowsStoredWithoutAnAccount() = runBlocking {
        accounts()
        // As the old importer stored them: no account on the row, category Transfer.
        repo.ingestAll(parse().map { it.copy(accountLast4 = null, rawHash = rawHashOf(Source.STATEMENT, "", it.timestamp, it.raw.lowercase())) })
        dao.txns.values.toList().forEach { dao.update(it.copy(category = Category.TRANSFER)) }
        assertEquals(4, repo.recomputeAccounts())
        assertTrue(dao.txns.values.none { it.category == Category.TRANSFER })
        assertTrue(dao.txns.values.all { it.accountLast4 == null })
        // Importing the file again adds nothing.
        assertEquals(mapOf(Repository.Outcome.DUPLICATE to 4), repo.ingestAll(parse()))
    }

    @Test fun aMaskedNumberNamesAnotherAccountOnlyInTransferContext() = runBlocking {
        accounts()
        val book = repo.loadBook()
        fun named(text: String, own: String? = null) = book.namedAccount(text, own)?.last4
        for (yes in listOf("TRANSFER TO XXXX2222", "IMPS-XXXXXXXX2222", "NEFT TRF A/c XX2222", "Self transfer to State Bank of India XX2222",
            "Sent from A/c XX1111 to A/c XX2222")) assertEquals(yes, "2222", named(yes, "1111"))
        for (no in listOf("XXXXXXXX2222", "Paid to A,612345678901,Debit,XXXXXXXX2222,450.00", "Debit,to,XXXXXXXX2222,450.00",
            "Paid by State Bank of India XX2222", "debited from A/c XX2222", "IMPS from A/c XX2222", "Your A/c XX2222 is debited"))
            assertNull(no, named(no))
        assertEquals("2222", book.namedAccount("", null, listOf("XXXXXXXX2222"))?.last4)
    }
}
