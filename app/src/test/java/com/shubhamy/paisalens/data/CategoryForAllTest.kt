package com.shubhamy.paisalens.data

import com.shubhamy.paisalens.core.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** "Use for all": the same payee, in the same direction, and nobody else. */
class CategoryForAllTest {
    private val t = 1_766_550_000_000L
    private val dao = FakeTxnDao()
    private val repo = Repository(dao, DirectTx) { t }
    private var n = 0L

    private suspend fun add(name: String, dir: Direction, paise: Long = 100_00 + n * 1_00): TxnEntity {
        val had = dao.txns.keys.toSet()
        repo.ingest(ParsedRecord(Source.MANUAL, "manual", t + 86_400_000L * n++, paise, dir, counterparty = name, rawHash = "h$n", raw = "$name $n"))
        return dao.txns.values.single { it.id !in had }
    }
    private fun cat(x: TxnEntity) = dao.txns.getValue(x.id).category

    @Test fun moneyReceivedStaysIncome() = runBlocking {
        val paid = add("RAHUL SHARMA", Direction.DEBIT); val paid2 = add("RAHUL SHARMA", Direction.DEBIT); val got = add("RAHUL SHARMA", Direction.CREDIT)
        assertEquals(Category.INCOME, cat(got))
        repo.setCategory(paid.id, Category.FOOD, true)
        assertEquals(Category.FOOD, cat(paid2))
        assertEquals(Category.INCOME, cat(got))
        assertEquals(Category.FOOD, cat(add("RAHUL SHARMA", Direction.DEBIT)))
        assertEquals(Category.INCOME, cat(add("RAHUL SHARMA", Direction.CREDIT)))
    }

    @Test fun moneyReceivedHasItsOwnChoice() = runBlocking {
        val paid = add("RAHUL SHARMA", Direction.DEBIT); val got = add("RAHUL SHARMA", Direction.CREDIT); val got2 = add("RAHUL SHARMA", Direction.CREDIT)
        val before = cat(paid)
        repo.setCategory(got.id, Category.RENT, true)
        assertEquals(Category.RENT, cat(got2))
        assertEquals(before, cat(paid))
        assertEquals(Category.RENT, cat(add("RAHUL SHARMA", Direction.CREDIT)))
    }

    @Test fun numbersAndHindiNamesDoNotShareAChoice() = runBlocking {
        val a = add("9876500001", Direction.DEBIT); val b = add("9876500002", Direction.DEBIT); val h = add("राम स्टोर", Direction.DEBIT)
        val was = cat(b) to cat(h)
        repo.setCategory(a.id, Category.RENT, true)
        assertEquals(was, cat(b) to cat(h))
        assertEquals(Category.RENT, cat(add("9876500001", Direction.DEBIT)))
        assertNotEquals(Category.RENT, cat(add("9876500003", Direction.DEBIT)))
    }

    @Test fun anOldChoiceSavedForNoNameIsIgnored() = runBlocking {
        dao.putOverride(CategoryOverrideEntity("", Category.RENT))
        assertNotEquals(Category.RENT, cat(add("9876500001", Direction.DEBIT)))
    }
}
