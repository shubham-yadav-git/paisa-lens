package com.shubhamy.paisalens.core

import com.shubhamy.paisalens.data.TxnEntity
import org.junit.Assert.*
import org.junit.Test
import java.time.YearMonth
import java.time.ZoneId

/** The picture is drawn from [ShareContent] alone, so what these find missing is missing from both forms. */
class ShareContentTest {
    private val zone = ZoneId.of("Asia/Kolkata")
    private val at = 1_798_486_380_000L // 29 Dec 2026, 1:03 am IST
    private val all = ShareOptions(account = true, reference = true, note = true, fullIds = true)

    private fun txn(cp: String? = "SWIGGY", dir: Direction = Direction.DEBIT, kind: Kind = Kind.PAYMENT, cat: Category = Category.FOOD, timeKnown: Boolean = true, note: String? = "for mum") =
        TxnEntity(1, 45050, dir, kind, Channel.UPI, at, cp, cat, accountLast4 = "1234", ref = "REF998877", timeKnown = timeKnown, note = note)

    private fun view(id: Long, merchant: String = "Swiggy", dir: Direction = Direction.DEBIT, kind: Kind = Kind.PAYMENT, cat: Category = Category.FOOD, excluded: Boolean = false, last4: String = "1234", account: String = "Salary account") =
        TxnView(id, 10000, dir, kind, cat, merchant, at - id * 60_000, accountLast4 = last4, excluded = excluded, accountName = account)

    /** Every string in it, however it's shown. */
    private fun ShareContent.everything() = toString() + "\n" + asText()

    private fun title(t: TxnEntity, o: ShareOptions = ShareOptions()) = ShareContent.of(t, o, zone).title

    @Test fun oneTransaction() {
        assertEquals("Paid to Swiggy: ₹450.50\nTue, 29 Dec 2026, 1:03 AM\nFood & dining\n\nShared from Paisa Lens. Not a payment receipt.",
            ShareContent.of(txn(), ShareOptions(), zone).asText())
        assertEquals("Tue, 29 Dec 2026", ShareContent.of(txn(timeKnown = false), ShareOptions(), zone).details.first())
    }

    @Test fun privateFieldsAreOffUntilSwitchedOn() {
        val off = ShareContent.of(txn(), ShareOptions(), zone).everything()
        for (s in listOf("1234", "REF998877", "mum")) assertFalse(s, s in off)
        val on = ShareContent.of(txn(), all, zone).everything()
        for (s in listOf("••1234", "REF998877", "for mum")) assertTrue(s, s in on)
        assertFalse("REF998877" in ShareContent.of(txn(), ShareOptions(account = true), zone).everything())
    }

    @Test fun idsUsedAsNamesArePartlyHidden() {
        for (cp in listOf("9876543210@ybl", "9876543210", "+91 98765 43210", "98765-43210", "50100123456789", "9876543210@YBL")) {
            val s = ShareContent.of(txn(cp), ShareOptions(), zone).everything()
            assertFalse("$cp in $s", Regex("""\d{5}""").containsMatchIn(s.replace(Regex("[ -]"), "").replace("2026", "")))
            assertTrue(s, "••••" in s)
        }
        assertEquals("Paid to 9876543210@ybl", title(txn("9876543210@ybl"), all))
        assertFalse("5678" in title(txn("A/c XX5678")))
    }

    @Test fun saysWhatHappened() {
        assertEquals("Failed payment to Swiggy", title(txn(kind = Kind.FAILED)))
        assertEquals("Refund from Ajio", title(txn("Ajio", Direction.CREDIT, Kind.REFUND, Category.REFUND)))
        assertEquals("Received from Ravi", title(txn("Ravi", Direction.CREDIT, cat = Category.INCOME)))
        assertEquals("Own-account transfer to Ravi", title(txn("Ravi", cat = Category.TRANSFER)))
        assertEquals("Paid", title(txn(null)))
        assertEquals("Paid", title(txn(" ")))
        for (k in Kind.entries) if (k != Kind.PAYMENT) assertFalse(k.name, title(txn(kind = k)).startsWith("Paid"))
    }

    @Test fun longAndHindiNamesSurvive() {
        assertEquals("Paid to शर्मा किराना स्टोर", title(txn("शर्मा किराना स्टोर")))
        assertTrue(title(txn("Very ".repeat(40) + "Long")).endsWith("Long"))
    }

    private fun share(f: TxnFilter, views: List<TxnView>, o: ShareOptions = ShareOptions()) = ShareContent.of(f.run(views, zone), listOf("HDFC ••1234", "Salary account"), o, zone)

    @Test fun accountNamesDoNotLeakThroughTitles() {
        val views = listOf(view(1), view(2, "Zomato"), view(3, "Zomato"))
        val s = Insights(zone).summary(views, YearMonth.of(2026, 12))
        // By ids with the account as title (Home), and by account (My accounts, a card).
        for (f in listOf(s.accountDrill("1234"), TxnFilter.account("1234", "Salary account"), TxnFilter.account("1234", "HDFC ••1234"), TxnFilter.account("1234", "Some card title"))) {
            val r = f.run(views, zone)
            // The list itself, and each narrower list opened from it.
            for (d in listOf(f) + r.chips.map { it.drill }) {
                val out = share(d, views).everything()
                for (leak in listOf("1234", "Salary", "Some card")) assertFalse("$leak in $out", d.title.contains(leak) && leak in out || leak != "Some card" && leak in out)
            }
        }
        assertTrue("Salary account" in share(s.accountDrill("1234"), views, all).title)
        assertTrue("One account" in share(s.accountDrill("1234"), views).title)
    }

    @Test fun payeeIdTitleIsHiddenInListsToo() {
        val views = listOf(view(1, "9876543210@ybl"), view(2, "9876543210@ybl", cat = Category.PEOPLE))
        val f = TxnFilter.merchant("9876543210@ybl")
        for (d in listOf(f) + f.run(views, zone).chips.map { it.drill }) assertFalse("9876543210" in share(d, views).everything())
    }

    @Test fun budgetsAndOtherTotalsStayOut() {
        val f = TxnFilter(basis = Basis.SPEND, title = "Food & dining", subtitle = "December 2026 · budget ₹9,999 · ₹7,777 last month")
        val c = share(f, listOf(view(1)))
        assertEquals("December 2026", c.details.first())
        assertFalse("9,999" in c.everything() || "7,777" in c.everything())
    }

    @Test fun budgetRowsReadAsSpending() {
        val c = share(TxnFilter(basis = Basis.NET_SPEND, title = "Overall budget", subtitle = "December 2026 · budget ₹50,000"), listOf(view(1)))
        assertEquals("Spending", c.title)
        assertFalse("udget" in c.everything())
    }

    @Test fun shareOfIncomeStaysOut() {
        assertFalse("23%" in share(TxnFilter(title = "Swiggy", subtitle = "Kept from income · 23% of income · 6 full months"), listOf(view(1))).everything())
    }

    @Test fun numbersInsideOddNamesAreHidden() {
        for ((cp, leak) in listOf("a/c no 123456" to "1234", "A/c ending 5678" to "5678", "NEFT CR 0012345 A/C 5678901" to "56789", "1234" to "1234",
            "987.654.3210" to "654", "(987) 654-3210" to "654", "98765.43210" to "765", "CHQ DEP 001234 AVL BAL 5,432.10" to "432", "Shop Bal Rs. 5,432.10" to "432"))
            assertFalse("$cp gave ${title(txn(cp))}", leak in title(txn(cp)))
        // Ordinary names with a number are left alone.
        for (n in listOf("Bar 1522", "Studio 24", "Balaji Stores", "7 Eleven")) assertEquals("Paid to ${Categorizer.displayName(n)}", title(txn(n)))
    }

    @Test fun accountNicknamesInTitles() {
        val f = TxnFilter(basis = Basis.SPEND, title = "Joint · Family", subtitle = "December 2026")
        assertEquals("One account", ShareContent.of(f.run(listOf(view(1)), zone), listOf("Joint · Family"), ShareOptions(), zone).title)
        val food = TxnFilter(basis = Basis.SPEND, title = Category.FOOD.label, category = Category.FOOD)
        assertEquals(Category.FOOD.label, ShareContent.of(food.run(listOf(view(1)), zone), listOf("Food"), ShareOptions(), zone).title)
        val cycle = TxnFilter(basis = Basis.COUNTED, accountLast4 = "1234", title = "Spent since statement", subtitle = "HDFC ••1234")
        val c = share(cycle, listOf(view(1)))
        assertEquals("Spent since statement", c.title)
        assertEquals("One account", c.details.first())
    }

    @Test fun listAddsUpAndIsCutShort() {
        val views = (1L..14L).map { view(it) } + view(20, "Failed Shop", kind = Kind.FAILED) + view(21, "Excluded Shop", excluded = true)
        val c = share(TxnFilter(title = "Transactions"), views)
        assertEquals("₹1,400", c.amount)
        assertEquals(10, c.sections.single().rows.size)
        assertEquals(4, c.sections.single().more)
        assertTrue("+ 4 more" in c.asText())
        assertFalse("Failed Shop" in c.everything() || "Excluded Shop" in c.everything())
        assertTrue(share(TxnFilter(title = "x"), emptyList()).sections.isEmpty())
    }

    @Test fun monthLeavesIncomeOut() {
        val views = listOf(view(1), view(2, "9876543210"), view(3, "Employer", Direction.CREDIT, cat = Category.INCOME), view(4, "Ajio", Direction.CREDIT, Kind.REFUND, Category.REFUND))
        val c = ShareContent.of(Insights(zone).summary(views, YearMonth.of(2026, 12)), ShareOptions())
        assertEquals("₹100", c.amount)
        assertEquals(listOf("₹200 spent − ₹100 refunds"), c.details)
        for (s in listOf("Employer", "9876543210", "1234", "Salary")) assertFalse(s, s in c.everything())
    }
}
