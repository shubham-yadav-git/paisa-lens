package com.shubhamy.paisalens.data

import com.shubhamy.paisalens.core.CardEventType
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class BackupCardEventsTest {
    @Test fun cardEventsRoundTripThroughBackupJson() {
        val withAll = CardEventEntity(3, "4002", "ICICI", CardEventType.STATEMENT, 23_456_00, 1_200_00, 20_695, 1_766_550_000_000, "h1")
        val sparse = CardEventEntity(4, "5566", "Axis", CardEventType.LIMIT, 1_23_456_00, null, null, 1_766_550_000_001, "h2")
        for (e in listOf(withAll, sparse)) {
            val json = with(Backup) { e.toJson() }.toString()
            assertEquals(e, Backup.cardEventFrom(JSONObject(json)))
        }
    }
}
