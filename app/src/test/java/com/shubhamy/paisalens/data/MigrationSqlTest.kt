package com.shubhamy.paisalens.data

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.sql.Connection
import java.sql.DriverManager

/**
 * Room's MigrationTestHelper needs a device, so this runs the same SQL on the JVM: build a v1
 * database from the exported 1.json, add data, apply [Migrations.V1_TO_V2], and check that every
 * table ends up exactly as a fresh v2 database from 2.json (columns, types, nullability, keys,
 * indices) and that the v1 rows are still there.
 */
class MigrationSqlTest {
    private fun schema(v: Int): JSONObject {
        var dir: File? = File("").absoluteFile
        while (dir != null) {
            listOf("schemas", "app/schemas").map { File(dir, "$it/com.shubhamy.paisalens.data.AppDatabase/$v.json") }.firstOrNull { it.exists() }
                ?.let { return JSONObject(it.readText()).getJSONObject("database") }
            dir = dir.parentFile
        }
        error("schema $v.json not found")
    }

    private fun create(c: Connection, db: JSONObject) {
        val entities = db.getJSONArray("entities")
        c.createStatement().use { st ->
            for (i in 0 until entities.length()) {
                val e = entities.getJSONObject(i)
                val name = e.getString("tableName")
                st.execute(e.getString("createSql").replace("\${TABLE_NAME}", name))
                val idx = e.optJSONArray("indices") ?: continue
                for (j in 0 until idx.length()) st.execute(idx.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", name))
            }
        }
    }

    private fun describe(c: Connection): Map<String, List<String>> {
        val out = sortedMapOf<String, List<String>>()
        val tables = c.createStatement().use { st ->
            st.executeQuery("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'").use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
        }
        for (t in tables) {
            val rows = mutableListOf<String>()
            c.createStatement().use { st ->
                st.executeQuery("PRAGMA table_info(`$t`)").use { rs -> while (rs.next()) rows += "col ${rs.getString("name")} ${rs.getString("type")} notnull=${rs.getInt("notnull")} pk=${rs.getInt("pk")} dflt=${rs.getString("dflt_value")}" }
                st.executeQuery("PRAGMA index_list(`$t`)").use { rs -> while (rs.next()) rows += "idx ${rs.getString("name")} unique=${rs.getInt("unique")}" }
            }
            c.createStatement().use { st ->
                st.executeQuery("SELECT sql FROM sqlite_master WHERE type='index' AND tbl_name='$t' AND sql IS NOT NULL").use { rs -> while (rs.next()) rows += "idxsql ${rs.getString(1)}" }
            }
            out[t] = rows.sorted()
        }
        return out
    }

    private fun mem(): Connection = DriverManager.getConnection("jdbc:sqlite::memory:")

    @Test fun migration1to2MatchesFreshV2AndKeepsData() {
        val v1 = schema(1); val v2 = schema(2)
        assertEquals(1, v1.getInt("version")); assertEquals(2, v2.getInt("version"))

        mem().use { migrated ->
            create(migrated, v1)
            migrated.createStatement().use { st ->
                st.execute("INSERT INTO txn (id, amountPaise, direction, kind, channel, timestamp, counterparty, category, categoryLocked, accountLast4, ref, timeKnown, excluded) " +
                    "VALUES (7, 64900, 'DEBIT', 'PAYMENT', 'UPI', 1766550000000, 'NETFLIX', 'ENTERTAINMENT', 0, '1234', NULL, 1, 0)")
                st.execute("INSERT INTO record (txnId, source, sender, timestamp, amountPaise, direction, kind, channel, accountLast4, balancePaise, rawHash, raw) " +
                    "VALUES (7, 'SMS', 'AD-HDFCBK', 1766550000000, 64900, 'DEBIT', 'PAYMENT', 'UPI', '1234', 4200000, 'h1', 'raw')")
                st.execute("INSERT INTO budget (`key`, monthlyPaise) VALUES ('ALL', 7500000)")
            }
            Migrations.V1_TO_V2.forEach { sql -> migrated.createStatement().use { it.execute(sql) } }

            mem().use { fresh ->
                create(fresh, v2)
                assertEquals(describe(fresh), describe(migrated))
            }
            migrated.createStatement().use { st ->
                st.executeQuery("SELECT COUNT(*) FROM txn").use { it.next(); assertEquals(1, it.getInt(1)) }
                st.executeQuery("SELECT balancePaise FROM record WHERE rawHash = 'h1'").use { it.next(); assertEquals(4200000L, it.getLong(1)) }
                st.executeQuery("SELECT monthlyPaise FROM budget").use { it.next(); assertEquals(7500000L, it.getLong(1)) }
                // The new table works and rawHash is unique.
                st.execute("INSERT INTO card_events (cardLast4, issuer, type, amountPaise, minDuePaise, dueDate, timestamp, rawHash) VALUES ('4002', 'ICICI', 'STATEMENT', 2345600, 120000, 20695, 1, 'c1')")
                assertThrows(java.sql.SQLException::class.java) {
                    st.execute("INSERT INTO card_events (cardLast4, issuer, type, amountPaise, timestamp, rawHash) VALUES ('4002', 'ICICI', 'LIMIT', 1, 2, 'c1')")
                }
            }
        }
    }

    @Test fun v1TablesUnchangedInV2() {
        fun tables(db: JSONObject) = db.getJSONArray("entities").let { a -> (0 until a.length()).associate { a.getJSONObject(it).getString("tableName") to a.getJSONObject(it).toString() } }
        val t1 = tables(schema(1)); val t2 = tables(schema(2))
        for ((name, json) in t1) assertEquals("table $name changed between v1 and v2", json, t2[name])
        assertEquals(t1.keys + "card_events", t2.keys)
    }

    @Test fun migrationSqlMatchesExportedSchema() {
        val e = schema(2).getJSONArray("entities").let { a -> (0 until a.length()).map { a.getJSONObject(it) }.single { it.getString("tableName") == "card_events" } }
        assertEquals(e.getString("createSql").replace("\${TABLE_NAME}", "card_events"), Migrations.V1_TO_V2[0])
        assertEquals(e.getJSONArray("indices").getJSONObject(0).getString("createSql").replace("\${TABLE_NAME}", "card_events"), Migrations.V1_TO_V2[1])
    }
}
