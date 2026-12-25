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
 * indices) and that the v1 rows are still there. The same for v2 -> v3 ([Migrations.V2_TO_V3]) and the
 * whole chain 1 -> 2 -> 3.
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

    private fun exec(c: Connection, sql: List<String>) = sql.forEach { q -> c.createStatement().use { it.execute(q) } }

    private fun count(c: Connection, sql: String): Long = c.createStatement().use { st -> st.executeQuery(sql).use { it.next(); it.getLong(1) } }

    private fun seedV2(c: Connection) = exec(c, listOf(
        "INSERT INTO txn (id, amountPaise, direction, kind, channel, timestamp, counterparty, category, categoryLocked, accountLast4, ref, timeKnown, excluded, note) " +
            "VALUES (7, 64900, 'DEBIT', 'PAYMENT', 'UPI', 1766550000000, 'NETFLIX', 'ENTERTAINMENT', 1, '1234', NULL, 1, 0, 'family')",
        "INSERT INTO txn (id, amountPaise, direction, kind, channel, timestamp, counterparty, category, categoryLocked, accountLast4, ref, timeKnown, excluded, transferPeerId) " +
            "VALUES (8, 1000000, 'CREDIT', 'PAYMENT', 'UPI', 1766550000000, NULL, 'TRANSFER', 0, '9876', NULL, 1, 0, 7)",
        "INSERT INTO record (txnId, source, sender, timestamp, amountPaise, direction, kind, channel, accountLast4, balancePaise, rawHash, raw) " +
            "VALUES (7, 'SMS', 'AD-HDFCBK', 1766550000000, 64900, 'DEBIT', 'PAYMENT', 'UPI', '1234', 4200000, 'h1', 'raw')",
        "INSERT INTO budget (`key`, monthlyPaise) VALUES ('ALL', 7500000)",
        "INSERT INTO card_events (cardLast4, issuer, type, amountPaise, minDuePaise, dueDate, timestamp, rawHash) VALUES ('4002', 'ICICI', 'STATEMENT', 2345600, 120000, 20695, 1, 'c1')",
    ))

    private fun assertV3Works(c: Connection) {
        exec(c, listOf(
            "INSERT INTO deleted_hashes (rawHash, deletedAt) VALUES ('h9', 1)",
            "INSERT INTO dismissals (`key`, kind, untilEpochDay, createdAt) VALUES ('netflix@20814', 'SKIP', 20821, 1)",
            "INSERT INTO dismissals (`key`, kind, untilEpochDay, createdAt) VALUES ('card:4002', 'HIDE_CARD', NULL, 2)",
        ))
        assertThrows(java.sql.SQLException::class.java) { exec(c, listOf("INSERT INTO deleted_hashes (rawHash, deletedAt) VALUES ('h9', 2)")) }
        assertThrows(java.sql.SQLException::class.java) { exec(c, listOf("INSERT INTO dismissals (`key`, kind, createdAt) VALUES ('card:4002', 'NOT_BILL', 3)")) }
        assertEquals(2, count(c, "SELECT COUNT(*) FROM dismissals"))
    }

    @Test fun migration2to3MatchesFreshV3AndKeepsData() {
        assertEquals(3, schema(3).getInt("version"))
        mem().use { migrated ->
            create(migrated, schema(2))
            seedV2(migrated)
            exec(migrated, Migrations.V2_TO_V3)
            mem().use { fresh -> create(fresh, schema(3)); assertEquals(describe(fresh), describe(migrated)) }
            assertEquals(2, count(migrated, "SELECT COUNT(*) FROM txn"))
            assertEquals(1, count(migrated, "SELECT COUNT(*) FROM record WHERE rawHash = 'h1'"))
            assertEquals(1, count(migrated, "SELECT COUNT(*) FROM card_events"))
            assertEquals(7, count(migrated, "SELECT transferPeerId FROM txn WHERE id = 8"))
            assertEquals(1, count(migrated, "SELECT COUNT(*) FROM txn WHERE note = 'family' AND categoryLocked = 1"))
            assertEquals(0, count(migrated, "SELECT COUNT(*) FROM deleted_hashes"))
            assertV3Works(migrated)
            // Running it again (CREATE TABLE IF NOT EXISTS) is harmless.
            exec(migrated, Migrations.V2_TO_V3)
        }
    }

    @Test fun migration1to2to3MatchesFreshV3AndKeepsData() {
        mem().use { migrated ->
            create(migrated, schema(1))
            exec(migrated, listOf(
                "INSERT INTO txn (id, amountPaise, direction, kind, channel, timestamp, counterparty, category, categoryLocked, accountLast4, ref, timeKnown, excluded) " +
                    "VALUES (7, 64900, 'DEBIT', 'PAYMENT', 'UPI', 1766550000000, 'NETFLIX', 'ENTERTAINMENT', 0, '1234', NULL, 1, 0)",
                "INSERT INTO record (txnId, source, sender, timestamp, amountPaise, direction, kind, channel, accountLast4, balancePaise, rawHash, raw) " +
                    "VALUES (7, 'SMS', 'AD-HDFCBK', 1766550000000, 64900, 'DEBIT', 'PAYMENT', 'UPI', '1234', 4200000, 'h1', 'raw')",
            ))
            exec(migrated, Migrations.V1_TO_V2)
            exec(migrated, Migrations.V2_TO_V3)
            mem().use { fresh -> create(fresh, schema(3)); assertEquals(describe(fresh), describe(migrated)) }
            assertEquals(1, count(migrated, "SELECT COUNT(*) FROM txn"))
            assertEquals(4200000, count(migrated, "SELECT balancePaise FROM record WHERE rawHash = 'h1'"))
            assertV3Works(migrated)
        }
    }

    @Test fun v2TablesUnchangedInV3() {
        fun tables(db: JSONObject) = db.getJSONArray("entities").let { a -> (0 until a.length()).associate { a.getJSONObject(it).getString("tableName") to a.getJSONObject(it).toString() } }
        val t2 = tables(schema(2)); val t3 = tables(schema(3))
        for ((name, json) in t2) assertEquals("table $name changed between v2 and v3", json, t3[name])
        assertEquals(t2.keys + "deleted_hashes" + "dismissals", t3.keys)
    }

    @Test fun migration3SqlMatchesExportedSchema() {
        val entities = schema(3).getJSONArray("entities").let { a -> (0 until a.length()).map { a.getJSONObject(it) } }
        for ((i, name) in listOf("deleted_hashes", "dismissals").withIndex()) {
            val e = entities.single { it.getString("tableName") == name }
            assertEquals(e.getString("createSql").replace("\${TABLE_NAME}", name), Migrations.V2_TO_V3[i])
            assertNull(e.optJSONArray("indices")?.takeIf { it.length() > 0 })
        }
    }
    // ---- v4: accounts and self_ids ----

    private fun assertV4Works(c: Connection) {
        exec(c, listOf(
            "INSERT INTO accounts (`key`, last4, bank, type, nickname, linkedTo, createdAt) VALUES ('acct:1234', '1234', 'HDFC', 'SAVINGS', 'Salary account', NULL, 1)",
            "INSERT INTO accounts (`key`, last4, bank, type, nickname, mine, linkedTo, manual, createdAt) VALUES ('acct:9999', '9999', 'HDFC', 'DEBIT_CARD', NULL, 1, 'acct:1234', 0, 2)",
            "INSERT INTO self_ids (value, kind, createdAt) VALUES ('SHUBHAM YADAV', 'NAME', 3)",
        ))
        // Defaults: mine = 1, manual = 0.
        assertEquals(1, count(c, "SELECT mine FROM accounts WHERE `key` = 'acct:1234'"))
        assertEquals(0, count(c, "SELECT manual FROM accounts WHERE `key` = 'acct:1234'"))
        assertThrows(java.sql.SQLException::class.java) { exec(c, listOf("INSERT INTO accounts (`key`, last4, createdAt) VALUES ('acct:1234', '1234', 4)")) }
        assertThrows(java.sql.SQLException::class.java) { exec(c, listOf("INSERT INTO self_ids (value, kind, createdAt) VALUES ('SHUBHAM YADAV', 'NAME', 5)")) }
    }

    @Test fun migration3to4MatchesFreshV4AndKeepsData() {
        assertEquals(4, schema(4).getInt("version"))
        mem().use { migrated ->
            create(migrated, schema(3))
            seedV2(migrated)
            assertV3Works(migrated)
            exec(migrated, Migrations.V3_TO_V4)
            mem().use { fresh -> create(fresh, schema(4)); assertEquals(describe(fresh), describe(migrated)) }
            assertEquals(2, count(migrated, "SELECT COUNT(*) FROM txn"))
            assertEquals(7, count(migrated, "SELECT transferPeerId FROM txn WHERE id = 8"))
            assertEquals(1, count(migrated, "SELECT COUNT(*) FROM txn WHERE note = 'family' AND categoryLocked = 1"))
            assertEquals(1, count(migrated, "SELECT COUNT(*) FROM card_events"))
            assertEquals(2, count(migrated, "SELECT COUNT(*) FROM dismissals"))
            assertEquals(0, count(migrated, "SELECT COUNT(*) FROM accounts"))
            assertV4Works(migrated)
            exec(migrated, Migrations.V3_TO_V4)
        }
    }

    @Test fun migration1to2to3to4MatchesFreshV4AndKeepsData() {
        mem().use { migrated ->
            create(migrated, schema(1))
            exec(migrated, listOf(
                "INSERT INTO txn (id, amountPaise, direction, kind, channel, timestamp, counterparty, category, categoryLocked, accountLast4, ref, timeKnown, excluded) " +
                    "VALUES (7, 64900, 'DEBIT', 'PAYMENT', 'UPI', 1766550000000, 'NETFLIX', 'ENTERTAINMENT', 0, '1234', NULL, 1, 0)",
                "INSERT INTO record (txnId, source, sender, timestamp, amountPaise, direction, kind, channel, accountLast4, balancePaise, rawHash, raw) " +
                    "VALUES (7, 'SMS', 'AD-HDFCBK', 1766550000000, 64900, 'DEBIT', 'PAYMENT', 'UPI', '1234', 4200000, 'h1', 'raw')",
            ))
            exec(migrated, Migrations.V1_TO_V2)
            exec(migrated, Migrations.V2_TO_V3)
            exec(migrated, Migrations.V3_TO_V4)
            mem().use { fresh -> create(fresh, schema(4)); assertEquals(describe(fresh), describe(migrated)) }
            assertEquals(1, count(migrated, "SELECT COUNT(*) FROM txn"))
            assertEquals(4200000, count(migrated, "SELECT balancePaise FROM record WHERE rawHash = 'h1'"))
            assertV3Works(migrated)
            assertV4Works(migrated)
        }
    }

    @Test fun v3TablesUnchangedInV4() {
        fun tables(db: JSONObject) = db.getJSONArray("entities").let { a -> (0 until a.length()).associate { a.getJSONObject(it).getString("tableName") to a.getJSONObject(it).toString() } }
        val t3 = tables(schema(3)); val t4 = tables(schema(4))
        for ((name, json) in t3) assertEquals("table $name changed between v3 and v4", json, t4[name])
        assertEquals(t3.keys + "accounts" + "self_ids", t4.keys)
    }

    @Test fun migration4SqlMatchesExportedSchema() {
        val entities = schema(4).getJSONArray("entities").let { a -> (0 until a.length()).map { a.getJSONObject(it) } }
        for ((i, name) in listOf("accounts", "self_ids").withIndex()) {
            val e = entities.single { it.getString("tableName") == name }
            assertEquals(e.getString("createSql").replace("\${TABLE_NAME}", name), Migrations.V3_TO_V4[i])
            assertNull(e.optJSONArray("indices")?.takeIf { it.length() > 0 })
        }
    }

    // ---- v5: reconciliations and statement_imports ----

    private fun assertV5Works(c: Connection) {
        exec(c, listOf(
            "INSERT INTO reconciliations (accountKey, throughDay, closingPaise, createdAt) VALUES ('acct:1234', 20787, 11245075, 1)",
            "INSERT INTO reconciliations (accountKey, throughDay, closingPaise, createdAt) VALUES ('acct:1234', 20818, NULL, 2)",
            "INSERT INTO statement_imports (accountKey, fileName, fromDay, toDay, openingPaise, closingPaise, rows, skipped, skippedText, importedAt) " +
                "VALUES ('acct:1234', 'hdfc-nov.pdf', 20758, 20787, 100, 200, 30, 1, '[\"2026-11-3 ???\"]', 3)",
            "INSERT INTO statement_imports (accountKey, fileName, fromDay, toDay, openingPaise, closingPaise, rows, skipped, skippedText, importedAt) " +
                "VALUES (NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, 4)",
        ))
        assertEquals(2, count(c, "SELECT COUNT(*) FROM reconciliations"))
        assertEquals(2, count(c, "SELECT MAX(id) FROM statement_imports"))
        // (accountKey, throughDay) is the key; importedAt is required.
        assertThrows(java.sql.SQLException::class.java) { exec(c, listOf("INSERT INTO reconciliations (accountKey, throughDay, createdAt) VALUES ('acct:1234', 20787, 5)")) }
        assertThrows(java.sql.SQLException::class.java) { exec(c, listOf("INSERT INTO statement_imports (accountKey) VALUES ('acct:1')")) }
    }

    @Test fun migration4to5MatchesFreshV5AndKeepsData() {
        assertEquals(5, schema(5).getInt("version"))
        mem().use { migrated ->
            create(migrated, schema(4))
            seedV2(migrated)
            assertV3Works(migrated)
            assertV4Works(migrated)
            exec(migrated, Migrations.V4_TO_V5)
            mem().use { fresh -> create(fresh, schema(5)); assertEquals(describe(fresh), describe(migrated)) }
            assertEquals(2, count(migrated, "SELECT COUNT(*) FROM txn"))
            assertEquals(7, count(migrated, "SELECT transferPeerId FROM txn WHERE id = 8"))
            assertEquals(1, count(migrated, "SELECT COUNT(*) FROM txn WHERE note = 'family' AND categoryLocked = 1"))
            assertEquals(1, count(migrated, "SELECT COUNT(*) FROM card_events"))
            assertEquals(2, count(migrated, "SELECT COUNT(*) FROM dismissals"))
            assertEquals(2, count(migrated, "SELECT COUNT(*) FROM accounts"))
            assertEquals(1, count(migrated, "SELECT COUNT(*) FROM self_ids"))
            assertEquals(0, count(migrated, "SELECT COUNT(*) FROM reconciliations"))
            assertV5Works(migrated)
            exec(migrated, Migrations.V4_TO_V5)
        }
    }

    @Test fun migration1to5ChainMatchesFreshV5AndKeepsData() {
        mem().use { migrated ->
            create(migrated, schema(1))
            exec(migrated, listOf(
                "INSERT INTO txn (id, amountPaise, direction, kind, channel, timestamp, counterparty, category, categoryLocked, accountLast4, ref, timeKnown, excluded) " +
                    "VALUES (7, 64900, 'DEBIT', 'PAYMENT', 'UPI', 1766550000000, 'NETFLIX', 'ENTERTAINMENT', 0, '1234', NULL, 1, 0)",
                "INSERT INTO record (txnId, source, sender, timestamp, amountPaise, direction, kind, channel, accountLast4, balancePaise, rawHash, raw) " +
                    "VALUES (7, 'SMS', 'AD-HDFCBK', 1766550000000, 64900, 'DEBIT', 'PAYMENT', 'UPI', '1234', 4200000, 'h1', 'raw')",
            ))
            exec(migrated, Migrations.V1_TO_V2)
            exec(migrated, Migrations.V2_TO_V3)
            exec(migrated, Migrations.V3_TO_V4)
            exec(migrated, Migrations.V4_TO_V5)
            mem().use { fresh -> create(fresh, schema(5)); assertEquals(describe(fresh), describe(migrated)) }
            assertEquals(1, count(migrated, "SELECT COUNT(*) FROM txn"))
            assertEquals(4200000, count(migrated, "SELECT balancePaise FROM record WHERE rawHash = 'h1'"))
            assertV3Works(migrated)
            assertV4Works(migrated)
            assertV5Works(migrated)
        }
    }

    @Test fun v4TablesUnchangedInV5() {
        fun tables(db: JSONObject) = db.getJSONArray("entities").let { a -> (0 until a.length()).associate { a.getJSONObject(it).getString("tableName") to a.getJSONObject(it).toString() } }
        val t4 = tables(schema(4)); val t5 = tables(schema(5))
        for ((name, json) in t4) assertEquals("table $name changed between v4 and v5", json, t5[name])
        assertEquals(t4.keys + "reconciliations" + "statement_imports", t5.keys)
    }

    @Test fun migration5SqlMatchesExportedSchema() {
        val entities = schema(5).getJSONArray("entities").let { a -> (0 until a.length()).map { a.getJSONObject(it) } }
        for ((i, name) in listOf("reconciliations", "statement_imports").withIndex()) {
            val e = entities.single { it.getString("tableName") == name }
            assertEquals(e.getString("createSql").replace("\${TABLE_NAME}", name), Migrations.V4_TO_V5[i])
            assertNull(e.optJSONArray("indices")?.takeIf { it.length() > 0 })
        }
    }

    // ---- v6: ai_records ----

    private fun assertV6Works(c: Connection) {
        exec(c, listOf("INSERT INTO ai_records (rawHash, createdAt) VALUES ('h1', 1)", "INSERT INTO ai_records (rawHash) VALUES ('h2')"))
        assertEquals(2, count(c, "SELECT COUNT(*) FROM ai_records"))
        assertThrows(java.sql.SQLException::class.java) { exec(c, listOf("INSERT INTO ai_records (rawHash, createdAt) VALUES ('h1', 2)")) }
    }

    @Test fun migration5to6MatchesFreshV6AndKeepsData() {
        assertEquals(6, schema(6).getInt("version"))
        mem().use { migrated ->
            create(migrated, schema(5))
            seedV2(migrated); assertV3Works(migrated); assertV4Works(migrated); assertV5Works(migrated)
            exec(migrated, Migrations.V5_TO_V6)
            mem().use { fresh -> create(fresh, schema(6)); assertEquals(describe(fresh), describe(migrated)) }
            assertEquals(2, count(migrated, "SELECT COUNT(*) FROM txn"))
            assertEquals(1, count(migrated, "SELECT COUNT(*) FROM record WHERE rawHash = 'h1'"))
            assertEquals(2, count(migrated, "SELECT COUNT(*) FROM reconciliations"))
            assertEquals(2, count(migrated, "SELECT COUNT(*) FROM statement_imports"))
            assertV6Works(migrated)
            exec(migrated, Migrations.V5_TO_V6)
        }
    }

    @Test fun migration1to6ChainMatchesFreshV6AndKeepsData() {
        mem().use { migrated ->
            create(migrated, schema(1))
            exec(migrated, listOf(
                "INSERT INTO txn (id, amountPaise, direction, kind, channel, timestamp, counterparty, category, categoryLocked, accountLast4, ref, timeKnown, excluded) " +
                    "VALUES (7, 64900, 'DEBIT', 'PAYMENT', 'UPI', 1766550000000, 'NETFLIX', 'ENTERTAINMENT', 0, '1234', NULL, 1, 0)",
            ))
            listOf(Migrations.V1_TO_V2, Migrations.V2_TO_V3, Migrations.V3_TO_V4, Migrations.V4_TO_V5, Migrations.V5_TO_V6).forEach { exec(migrated, it) }
            mem().use { fresh -> create(fresh, schema(6)); assertEquals(describe(fresh), describe(migrated)) }
            assertEquals(1, count(migrated, "SELECT COUNT(*) FROM txn"))
            assertV6Works(migrated)
        }
    }

    @Test fun v5TablesUnchangedInV6AndSqlMatches() {
        fun tables(db: JSONObject) = db.getJSONArray("entities").let { a -> (0 until a.length()).associate { a.getJSONObject(it).getString("tableName") to a.getJSONObject(it) } }
        val t5 = tables(schema(5)); val t6 = tables(schema(6))
        for ((name, json) in t5) assertEquals("table $name changed between v5 and v6", json.toString(), t6[name].toString())
        assertEquals(t5.keys + "ai_records", t6.keys)
        assertEquals(t6.getValue("ai_records").getString("createSql").replace("\${TABLE_NAME}", "ai_records"), Migrations.V5_TO_V6.single())
    }

    @Test fun migration6to7MatchesFreshV7AndKeepsData() {
        mem().use { migrated ->
            create(migrated, schema(6))
            migrated.createStatement().use { st ->
                st.execute("INSERT INTO txn (id, amountPaise, direction, kind, channel, timestamp, category, categoryLocked, timeKnown, excluded) " +
                    "VALUES (7, 64900, 'DEBIT', 'PAYMENT', 'UPI', 1766550000000, 'OTHER', 0, 1, 0)")
                st.execute("INSERT INTO ai_records (rawHash, createdAt) VALUES ('h1', 1)")
            }
            Migrations.V6_TO_V7.forEach { sql -> migrated.createStatement().use { it.execute(sql) } }
            mem().use { fresh -> create(fresh, schema(7)); assertEquals(describe(fresh), describe(migrated)) }
            assertEquals(1, count(migrated, "SELECT COUNT(*) FROM txn"))
            assertEquals(1, count(migrated, "SELECT COUNT(*) FROM ai_records"))
            assertV7Works(migrated)
        }
    }

    @Test fun migration1to7MatchesFreshV7AndKeepsData() {
        mem().use { migrated ->
            create(migrated, schema(1))
            migrated.createStatement().use { st ->
                st.execute("INSERT INTO txn (id, amountPaise, direction, kind, channel, timestamp, category, categoryLocked, timeKnown, excluded) " +
                    "VALUES (7, 64900, 'DEBIT', 'PAYMENT', 'UPI', 1766550000000, 'OTHER', 0, 1, 0)")
            }
            (Migrations.V1_TO_V2 + Migrations.V2_TO_V3 + Migrations.V3_TO_V4 + Migrations.V4_TO_V5 + Migrations.V5_TO_V6 + Migrations.V6_TO_V7)
                .forEach { sql -> migrated.createStatement().use { it.execute(sql) } }
            mem().use { fresh -> create(fresh, schema(7)); assertEquals(describe(fresh), describe(migrated)) }
            assertEquals(1, count(migrated, "SELECT COUNT(*) FROM txn"))
            assertV7Works(migrated)
        }
    }

    @Test fun v6TablesUnchangedInV7() {
        fun tables(db: JSONObject) = db.getJSONArray("entities").let { a -> (0 until a.length()).associate { a.getJSONObject(it).getString("tableName") to a.getJSONObject(it) } }
        val t6 = tables(schema(6)); val t7 = tables(schema(7))
        for ((name, json) in t6) assertEquals("table $name changed between v6 and v7", json.toString(), t7[name].toString())
        assertEquals(t6.keys + "merchant_aliases", t7.keys)
    }

    private fun assertV7Works(c: Connection) {
        c.createStatement().use { it.execute("INSERT INTO merchant_aliases (a, b, createdAt) VALUES ('x', 'y', 5)") }
        assertEquals(1, count(c, "SELECT COUNT(*) FROM merchant_aliases WHERE same = 1 AND amountPaise = 0 AND day = 0"))
    }

    private fun seedTxn(c: Connection) = exec(c, listOf("INSERT INTO txn (id, amountPaise, direction, kind, channel, timestamp, category, categoryLocked, timeKnown, excluded) " +
        "VALUES (7, 64900, 'DEBIT', 'PAYMENT', 'UPI', 1766550000000, 'OTHER', 0, 1, 0)"))

    @Test fun migration7to8MatchesFreshV8AndKeepsData() {
        assertEquals(8, schema(8).getInt("version"))
        mem().use { migrated ->
            create(migrated, schema(7))
            seedTxn(migrated)
            exec(migrated, listOf("INSERT INTO merchant_aliases (a, b, createdAt) VALUES ('x', 'y', 5)"))
            exec(migrated, Migrations.V7_TO_V8)
            mem().use { fresh -> create(fresh, schema(8)); assertEquals(describe(fresh), describe(migrated)) }
            assertEquals(1, count(migrated, "SELECT COUNT(*) FROM txn"))
            assertEquals(1, count(migrated, "SELECT COUNT(*) FROM merchant_aliases"))
            assertV8Works(migrated)
        }
    }

    @Test fun migration1to8ChainMatchesFreshV8AndKeepsData() {
        mem().use { migrated ->
            create(migrated, schema(1))
            seedTxn(migrated)
            exec(migrated, Migrations.V1_TO_V2 + Migrations.V2_TO_V3 + Migrations.V3_TO_V4 + Migrations.V4_TO_V5 + Migrations.V5_TO_V6 +
                Migrations.V6_TO_V7 + Migrations.V7_TO_V8)
            mem().use { fresh -> create(fresh, schema(8)); assertEquals(describe(fresh), describe(migrated)) }
            assertEquals(1, count(migrated, "SELECT COUNT(*) FROM txn"))
            assertV8Works(migrated)
        }
    }

    @Test fun v7TablesUnchangedInV8AndSqlMatches() {
        fun tables(db: JSONObject) = db.getJSONArray("entities").let { a -> (0 until a.length()).associate { a.getJSONObject(it).getString("tableName") to a.getJSONObject(it) } }
        val t7 = tables(schema(7)); val t8 = tables(schema(8))
        for ((name, json) in t7) assertEquals("table $name changed between v7 and v8", json.toString(), t8[name].toString())
        assertEquals(t7.keys + "merge_reasons", t8.keys)
        assertEquals(t8.getValue("merge_reasons").getString("createSql").replace("\${TABLE_NAME}", "merge_reasons"), Migrations.V7_TO_V8.single())
    }

    private fun assertV8Works(c: Connection) {
        exec(c, listOf("INSERT INTO merge_reasons (rawHash, code, createdAt) VALUES ('h', 'ref', 1)"))
        assertEquals(1, count(c, "SELECT COUNT(*) FROM merge_reasons WHERE withHash IS NULL"))
    }
}
