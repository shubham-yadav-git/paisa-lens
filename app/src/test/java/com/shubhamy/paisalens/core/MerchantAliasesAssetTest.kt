package com.shubhamy.paisalens.core

import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** testdata/merchant-aliases.json (shared with iOS): the app's asset is that file, and the table is unambiguous. */
class MerchantAliasesAssetTest {
    @Test fun assetEqualsTestdata() {
        val dir = requireNotNull(System.getProperty("mergedAssets")) { "set by the testDebugUnitTest task" }
        assertArrayEquals(testdata(MerchantAliases.FILE_NAME).readBytes(), File(dir, MerchantAliases.FILE_NAME).readBytes())
    }

    private val table = sharedAliases()

    @Test fun everyNameReadsAsItsOwnBrand() {
        assertFalse(table.isEmpty)
        val seen = mutableMapOf<String, String>()
        for (b in table.brands) {
            for (n in b.names + b.prefixes) {
                val key = table.tokens(n).joinToString(" ")
                assertEquals("$n names two brands", b.brand, seen.getOrPut(key) { b.brand })
                assertFalse("$n is a gateway", table.identity(n).gatewayOnly)
                assertEquals(n, b.brand, table.identity(n).brand)
            }
            for (h in b.upi) assertEquals(h, b.brand, table.identity("$h@ybl").brand)
        }
    }

    @Test fun brandsAreMatchedByWholeWordsAndGatewaysAreNeutral() {
        for ((name, brand) in listOf("ANI Technologies Pvt Ltd" to "Ola", "BUNDL TECHNOLOGIES PRIVATE LIM" to "Swiggy", "Grofers India" to "Blinkit",
            "KIRANAKART TECHNOLOGIES" to "Zepto", "zomato-order@hdfcbank" to "Zomato", "PAYU*SWIGGY" to "Swiggy"))
            assertEquals(name, brand, table.identity(name).brand)
        for (name in listOf("Motorola", "Olam Agro", "Anil Kumar", "Jiomart Kirana", "paytmqr281005@paytm", "uberto@okaxis"))
            assertNull(name, table.identity(name).brand)
        for (name in listOf("BillDesk", "Razorpay Software Private Limited", "PayU Payments", "Paytm Payments Gateway", "PG", "CCAvenue")) {
            assertTrue(name, table.identity(name).gatewayOnly)
            assertEquals(name, 0.0, table.similarity(name, name), 0.0)
            assertNull("a gateway is never learned: $name", table.pairKey(name, "Sharma Stores"))
        }
        assertFalse(table.identity("Sunshine PG").gatewayOnly)
    }

    @Test fun refFamilies() {
        assertEquals(RefFamily.RRN, RefFamily.of("436512345000"))
        assertEquals(RefFamily.PHONEPE, RefFamily.of("T2612012115123456789"))
        assertEquals(RefFamily.AUTH, RefFamily.of("A1B2C3"))
        assertEquals(RefFamily.OTHER, RefFamily.of("HDFCN52026121012345"))
        assertFalse(RefFamily.conflicts("436512345000", "A1B2C3"))
        assertTrue(RefFamily.conflicts("436512345000", "436598765432"))
        assertTrue("unknown kinds stay strict", RefFamily.conflicts("436512345000", "HDFCN52026121012345"))
    }
}

fun testdata(name: String): File {
    var dir: File? = File("").absoluteFile
    while (dir != null && !File(dir, "testdata/$name").exists()) dir = dir.parentFile
    return File(dir!!, "testdata/$name")
}

fun sharedAliases() = MerchantAliases.parse(testdata(MerchantAliases.FILE_NAME).readText())
