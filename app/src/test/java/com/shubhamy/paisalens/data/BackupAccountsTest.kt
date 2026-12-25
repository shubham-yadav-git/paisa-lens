package com.shubhamy.paisalens.data

import com.shubhamy.paisalens.core.AccountType
import com.shubhamy.paisalens.core.SelfIdKind
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class BackupAccountsTest {
    @Test fun accountsAndSelfIdsRoundTripWithSharedKeys() {
        val a = listOf(
            AccountEntity("acct:1234", "1234", "HDFC", AccountType.SAVINGS.name, "Salary account", true, null, false, 1_766_550_000_000),
            AccountEntity("acct:9999", "9999", null, null, null, false, "acct:1234", true, 1_766_550_000_001),
        )
        val s = listOf(SelfIdEntity("SHUBHAM YADAV", SelfIdKind.NAME.name, 1), SelfIdEntity("shubham@okhdfc", SelfIdKind.VPA.name, 2))
        val aj = JSONArray(Backup.accountsJson(a).toString())
        val sj = JSONArray(Backup.selfIdsJson(s).toString())
        assertEquals(setOf("k", "l4", "b", "ty", "n", "m", "ln", "man", "t"), aj.getJSONObject(0).keys().asSequence().toSet())
        assertEquals(1, aj.getJSONObject(0).getInt("m"))
        assertEquals(0, aj.getJSONObject(1).getInt("m"))
        assertEquals(1, aj.getJSONObject(1).getInt("man"))
        assertTrue(aj.getJSONObject(1).isNull("b") && aj.getJSONObject(1).isNull("ty") && aj.getJSONObject(1).isNull("n"))
        assertEquals(setOf("v", "kind", "t"), sj.getJSONObject(0).keys().asSequence().toSet())
        assertEquals(a, Backup.accountsFrom(aj))
        assertEquals(s, Backup.selfIdsFrom(sj))
    }

    @Test fun missingKeysRestoreAsEmptyAndBooleansAreAccepted() {
        val old = JSONObject("""{"version":1,"txns":[],"records":[]}""")
        assertTrue(Backup.accountsFrom(old.optJSONArray("accounts")).isEmpty())
        assertTrue(Backup.selfIdsFrom(old.optJSONArray("selfIds")).isEmpty())
        val e = Backup.accountsFrom(JSONArray("""[{"k":"acct:5678","l4":"5678","b":null,"ty":"CREDIT_CARD","n":null,"m":false,"ln":null,"man":true,"t":3}]""")).single()
        assertFalse(e.mine); assertTrue(e.manual)
    }
}
