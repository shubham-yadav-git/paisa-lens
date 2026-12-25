package com.shubhamy.paisalens.data

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class BackupDismissalsTest {
    @Test fun dismissalsAndTombstonesRoundTripWithSharedKeys() {
        val d = listOf(DismissalEntity("netflix@20814", "SKIP", 20821, 1_766_550_000_000), DismissalEntity("card:4002", "HIDE_CARD", null, 1_766_550_000_001))
        val h = listOf(DeletedHashEntity("abc", 1_766_550_000_002), DeletedHashEntity("def", null))
        val dj = JSONArray(Backup.dismissalsJson(d).toString())
        val hj = JSONArray(Backup.deletedHashesJson(h).toString())
        assertEquals(setOf("k", "kind", "u", "t"), dj.getJSONObject(0).keys().asSequence().toSet())
        assertTrue(dj.getJSONObject(1).isNull("u"))
        assertEquals(setOf("h", "t"), hj.getJSONObject(0).keys().asSequence().toSet())
        assertEquals(d, Backup.dismissalsFrom(dj))
        assertEquals(h, Backup.deletedHashesFrom(hj))
    }

    @Test fun missingKeysRestoreAsEmpty() {
        val old = JSONObject("""{"version":1,"txns":[],"records":[]}""")
        assertTrue(Backup.dismissalsFrom(old.optJSONArray("dismissals")).isEmpty())
        assertTrue(Backup.deletedHashesFrom(old.optJSONArray("deletedHashes")).isEmpty())
    }

    @Test fun unknownKindIsKeptButIgnored() {
        val e = Backup.dismissalsFrom(JSONArray("""[{"k":"x","kind":"FUTURE","u":null,"t":5}]""")).single()
        assertNull(e.toDismissal())
    }
}
