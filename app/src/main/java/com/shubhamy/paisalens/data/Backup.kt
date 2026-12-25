package com.shubhamy.paisalens.data

import androidx.room.withTransaction
import com.shubhamy.paisalens.core.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Encrypted backup file (AES-256-GCM, key from the user's passphrase via PBKDF2).
 * The user picks where it goes with the system file picker; the app itself never uploads it.
 */
object Backup {
    private val MAGIC = "PLB1".toByteArray()
    private const val ITER = 210_000

    class WrongPassphrase : Exception("Wrong passphrase or damaged file")

    suspend fun export(db: AppDatabase, passphrase: CharArray, out: OutputStream) {
        val dao = db.txns()
        val root = JSONObject()
        root.put("version", 1)
        root.put("txns", JSONArray().apply { dao.all().forEach { put(it.toJson()) } })
        val recs = dao.recordsFor(dao.all().map { it.id })
        root.put("records", JSONArray().apply { recs.forEach { put(it.toJson()) } })
        root.put("overrides", JSONArray().apply { dao.overrides().forEach { put(JSONObject().put("k", it.merchantKey).put("c", it.category.name)) } })
        root.put("budgets", JSONArray().apply { dao.budgets().forEach { put(JSONObject().put("k", it.key).put("p", it.monthlyPaise)) } })
        root.put("cardEvents", JSONArray().apply { dao.cardEvents().forEach { put(it.toJson()) } })
        root.put("dismissals", dismissalsJson(dao.dismissals()))
        root.put("deletedHashes", deletedHashesJson(dao.deletedHashes()))
        root.put("accounts", accountsJson(dao.accounts()))
        root.put("selfIds", selfIdsJson(dao.selfIds()))
        root.put("reconciliations", reconciliationsJson(dao.reconciliations()))
        root.put("statementImports", statementImportsJson(dao.statementImports()))
        root.put("aiRecords", aiRecordsJson(dao.aiRecords()))
        root.put("merchantAliases", merchantAliasesJson(dao.merchantPairs()))
        root.put("mergeReasons", mergeReasonsJson(dao.mergeReasons()))
        val plain = root.toString().toByteArray()
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key(passphrase, salt))
        out.write(MAGIC); out.write(salt); out.write(c.iv); out.write(c.doFinal(plain)); out.flush()
    }

    /** Replaces all data with the backup's contents. */
    suspend fun restore(db: AppDatabase, passphrase: CharArray, input: InputStream) {
        val all = input.readBytes()
        if (all.size < 4 + 16 + 12 + 16 || !all.copyOfRange(0, 4).contentEquals(MAGIC)) throw WrongPassphrase()
        val salt = all.copyOfRange(4, 20); val iv = all.copyOfRange(20, 32)
        val plain = try {
            Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key(passphrase, salt), GCMParameterSpec(128, iv)) }
                .doFinal(all, 32, all.size - 32)
        } catch (e: Exception) { throw WrongPassphrase() }
        val root = JSONObject(String(plain))
        db.withTransaction {
            db.clearAllTables()
            val dao = db.txns()
            root.getJSONArray("txns").forEachObj { dao.insert(txnFrom(it)) }
            root.getJSONArray("records").forEachObj { dao.insertRecord(recordFrom(it)) }
            root.getJSONArray("overrides").forEachObj { dao.putOverride(CategoryOverrideEntity(it.getString("k"), Category.valueOf(it.getString("c")))) }
            root.getJSONArray("budgets").forEachObj { dao.putBudget(BudgetEntity(it.getString("k"), it.getLong("p"))) }
            // Backups made before card tracking have no card events.
            root.optJSONArray("cardEvents")?.forEachObj { dao.insertCardEvent(cardEventFrom(it)) }
            // Older backups have neither: restored as empty.
            dismissalsFrom(root.optJSONArray("dismissals")).forEach { dao.putDismissal(it) }
            deletedHashesFrom(root.optJSONArray("deletedHashes")).takeIf { it.isNotEmpty() }?.let { dao.putDeletedHashes(it) }
            // Backups made before "My accounts" have neither: restored as empty.
            accountsFrom(root.optJSONArray("accounts")).forEach { dao.putAccount(it) }
            selfIdsFrom(root.optJSONArray("selfIds")).forEach { dao.putSelfId(it) }
            // Backups made before reconciliation have neither: restored as empty.
            reconciliationsFrom(root.optJSONArray("reconciliations")).forEach { dao.putReconciliation(it) }
            statementImportsFrom(root.optJSONArray("statementImports")).forEach { dao.putStatementImport(it) }
            aiRecordsFrom(root.optJSONArray("aiRecords")).forEach { dao.putAiRecord(it) }
            merchantAliasesFrom(root.optJSONArray("merchantAliases")).forEach { dao.putMerchantPair(it) }
            mergeReasonsFrom(root.optJSONArray("mergeReasons")).forEach { dao.putMergeReason(it) }
        }
    }

    private fun key(pass: CharArray, salt: ByteArray): SecretKeySpec {
        val f = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        return SecretKeySpec(f.generateSecret(PBEKeySpec(pass, salt, ITER, 256)).encoded, "AES")
    }

    private inline fun JSONArray.forEachObj(block: (JSONObject) -> Unit) { for (i in 0 until length()) block(getJSONObject(i)) }
    private fun JSONObject.optStr(k: String) = if (isNull(k)) null else optString(k)
    private fun JSONObject.optLongOrNull(k: String) = if (isNull(k) || !has(k)) null else getLong(k)

    private fun TxnEntity.toJson() = JSONObject().put("id", id).put("a", amountPaise).put("d", direction.name).put("k", kind.name)
        .put("ch", channel.name).put("t", timestamp).put("cp", counterparty ?: JSONObject.NULL).put("c", category.name).put("cl", categoryLocked)
        .put("ac", accountLast4 ?: JSONObject.NULL).put("r", ref ?: JSONObject.NULL).put("tk", timeKnown).put("x", excluded)
        .put("tp", transferPeerId ?: JSONObject.NULL).put("of", offsetOfId ?: JSONObject.NULL).put("n", note ?: JSONObject.NULL)

    private fun txnFrom(o: JSONObject) = TxnEntity(o.getLong("id"), o.getLong("a"), Direction.valueOf(o.getString("d")), Kind.valueOf(o.getString("k")),
        Channel.valueOf(o.getString("ch")), o.getLong("t"), o.optStr("cp"), Category.valueOf(o.getString("c")), o.getBoolean("cl"),
        o.optStr("ac"), o.optStr("r"), o.getBoolean("tk"), o.getBoolean("x"), o.optLongOrNull("tp"), o.optLongOrNull("of"), o.optStr("n"))

    private fun RecordEntity.toJson() = JSONObject().put("id", id).put("tx", txnId).put("s", source.name).put("se", sender).put("t", timestamp)
        .put("a", amountPaise).put("d", direction.name).put("k", kind.name).put("ch", channel.name).put("r", ref ?: JSONObject.NULL)
        .put("ac", accountLast4 ?: JSONObject.NULL).put("cp", counterparty ?: JSONObject.NULL).put("b", balancePaise ?: JSONObject.NULL)
        .put("h", rawHash).put("raw", raw)

    internal fun CardEventEntity.toJson() = JSONObject().put("id", id).put("c", cardLast4).put("is", issuer).put("ty", type.name)
        .put("a", amountPaise).put("m", minDuePaise ?: JSONObject.NULL).put("dd", dueDate ?: JSONObject.NULL).put("t", timestamp).put("h", rawHash)

    internal fun cardEventFrom(o: JSONObject) = CardEventEntity(o.getLong("id"), o.getString("c"), o.getString("is"), CardEventType.valueOf(o.getString("ty")),
        o.getLong("a"), o.optLongOrNull("m"), o.optLongOrNull("dd"), o.getLong("t"), o.getString("h"))

    /** "dismissals": [{"k","kind","u","t"}], u = untilEpochDay or null. Same keys on iOS. */
    internal fun dismissalsJson(list: List<DismissalEntity>) = JSONArray().apply {
        list.forEach { put(JSONObject().put("k", it.key).put("kind", it.kind).put("u", it.untilEpochDay ?: JSONObject.NULL).put("t", it.createdAt)) }
    }

    internal fun dismissalsFrom(a: JSONArray?): List<DismissalEntity> = buildList {
        a?.forEachObj { add(DismissalEntity(it.getString("k"), it.getString("kind"), it.optLongOrNull("u"), it.optLong("t", 0))) }
    }

    /** "deletedHashes": [{"h","t"}]. */
    internal fun deletedHashesJson(list: List<DeletedHashEntity>) = JSONArray().apply {
        list.forEach { put(JSONObject().put("h", it.rawHash).put("t", it.deletedAt ?: JSONObject.NULL)) }
    }

    internal fun deletedHashesFrom(a: JSONArray?): List<DeletedHashEntity> = buildList {
        a?.forEachObj { add(DeletedHashEntity(it.getString("h"), it.optLongOrNull("t"))) }
    }

    /** "accounts": [{"k","l4","b","ty","n","m","ln","man","t"}], m / man = 1 or 0, nulls allowed. Same keys on iOS. */
    internal fun accountsJson(list: List<AccountEntity>) = JSONArray().apply {
        list.forEach {
            put(JSONObject().put("k", it.key).put("l4", it.last4).put("b", it.bank ?: JSONObject.NULL).put("ty", it.type ?: JSONObject.NULL)
                .put("n", it.nickname ?: JSONObject.NULL).put("m", if (it.mine) 1 else 0).put("ln", it.linkedTo ?: JSONObject.NULL)
                .put("man", if (it.manual) 1 else 0).put("t", it.createdAt))
        }
    }

    /** Also reads true/false for m / man; a missing m means mine. */
    internal fun accountsFrom(a: JSONArray?): List<AccountEntity> = buildList {
        a?.forEachObj { o ->
            fun flag(k: String, default: Boolean) = when (val v = o.opt(k)) { null, JSONObject.NULL -> default; is Boolean -> v; is Number -> v.toInt() != 0; else -> v.toString() == "1" || v.toString() == "true" }
            add(AccountEntity(o.getString("k"), o.optStr("l4") ?: o.getString("k").removePrefix("acct:"), o.optStr("b"), o.optStr("ty"), o.optStr("n"),
                flag("m", true), o.optStr("ln"), flag("man", false), o.optLong("t", 0)))
        }
    }

    /** "selfIds": [{"v","kind","t"}]. */
    internal fun selfIdsJson(list: List<SelfIdEntity>) = JSONArray().apply {
        list.forEach { put(JSONObject().put("v", it.value).put("kind", it.kind).put("t", it.createdAt)) }
    }

    internal fun selfIdsFrom(a: JSONArray?): List<SelfIdEntity> = buildList {
        a?.forEachObj { add(SelfIdEntity(it.getString("v"), it.getString("kind"), it.optLong("t", 0))) }
    }

    /** "reconciliations": [{"a","d","c","t"}]: account key, through day, closing balance (or null), created. Same keys on iOS. */
    internal fun reconciliationsJson(list: List<ReconciliationEntity>) = JSONArray().apply {
        list.forEach { put(JSONObject().put("a", it.accountKey).put("d", it.throughDay).put("c", it.closingPaise ?: JSONObject.NULL).put("t", it.createdAt)) }
    }

    internal fun reconciliationsFrom(a: JSONArray?): List<ReconciliationEntity> = buildList {
        a?.forEachObj { add(ReconciliationEntity(it.getString("a"), it.getLong("d"), it.optLongOrNull("c"), it.optLong("t", 0))) }
    }

    /** "statementImports": [{"id","a","f","fd","td","o","c","r","s","st","t"}]; st = the skipped rows as a JSON array string. Same keys on iOS. */
    internal fun statementImportsJson(list: List<StatementImportEntity>) = JSONArray().apply {
        list.forEach {
            put(JSONObject().put("id", it.id).put("a", it.accountKey ?: JSONObject.NULL).put("f", it.fileName ?: JSONObject.NULL)
                .put("fd", it.fromDay ?: JSONObject.NULL).put("td", it.toDay ?: JSONObject.NULL).put("o", it.openingPaise ?: JSONObject.NULL)
                .put("c", it.closingPaise ?: JSONObject.NULL).put("r", it.rows ?: JSONObject.NULL).put("s", it.skipped ?: JSONObject.NULL)
                .put("st", it.skippedText ?: JSONObject.NULL).put("t", it.importedAt))
        }
    }

    internal fun statementImportsFrom(a: JSONArray?): List<StatementImportEntity> = buildList {
        a?.forEachObj { o ->
            add(StatementImportEntity(o.getLong("id"), o.optStr("a"), o.optStr("f"), o.optLongOrNull("fd"), o.optLongOrNull("td"), o.optLongOrNull("o"),
                o.optLongOrNull("c"), o.optLongOrNull("r")?.toInt(), o.optLongOrNull("s")?.toInt(), o.optStr("st"), o.optLong("t", 0)))
        }
    }

    /** "aiRecords": [{"h","t"}]: rawHash of a record read by on-device AI, when (or null). Same keys on iOS. */
    internal fun aiRecordsJson(list: List<AiRecordEntity>) = JSONArray().apply {
        list.forEach { put(JSONObject().put("h", it.rawHash).put("t", it.createdAt ?: JSONObject.NULL)) }
    }

    internal fun aiRecordsFrom(a: JSONArray?): List<AiRecordEntity> = buildList {
        a?.forEachObj { add(AiRecordEntity(it.getString("h"), it.optLongOrNull("t"))) }
    }

    /** "merchantAliases": [{"a","b","t","s","p","d"}], s = 1 (same) or 0, p / d = amount and day of a "no". Same keys on iOS. */
    internal fun merchantAliasesJson(list: List<MerchantAliasEntity>) = JSONArray().apply {
        list.forEach { put(JSONObject().put("a", it.a).put("b", it.b).put("t", it.createdAt).put("s", if (it.same) 1 else 0).put("p", it.amountPaise).put("d", it.day)) }
    }

    /** A missing "s" means a confirmed pair; true / false are read too. */
    internal fun merchantAliasesFrom(a: JSONArray?): List<MerchantAliasEntity> = buildList {
        a?.forEachObj { o ->
            val x = o.optStr("a") ?: return@forEachObj
            val y = o.optStr("b") ?: return@forEachObj
            val same = when (val v = o.opt("s")) { null -> true; is Boolean -> v; is Number -> v.toInt() != 0; else -> v.toString() == "1" || v.toString() == "true" }
            add(MerchantAliasEntity(x, y, o.optLong("t", 0), same, o.optLong("p", 0), o.optLong("d", 0)))
        }
    }

    /** "mergeReasons": [{"h","w","c","t"}]: joined record, the record that showed it (or null), code, when. Same keys on iOS. */
    internal fun mergeReasonsJson(list: List<MergeReasonEntity>) = JSONArray().apply {
        list.forEach { put(JSONObject().put("h", it.rawHash).put("w", it.withHash ?: JSONObject.NULL).put("c", it.code).put("t", it.createdAt)) }
    }

    /** Absent → empty; rows with a code this version doesn't know are skipped. */
    internal fun mergeReasonsFrom(a: JSONArray?): List<MergeReasonEntity> = buildList {
        a?.forEachObj { o ->
            val h = o.optStr("h") ?: return@forEachObj
            val code = Matcher.MergeCode.of(o.optStr("c")) ?: return@forEachObj
            add(MergeReasonEntity(h, o.optStr("w"), code.code, o.optLong("t", 0)))
        }
    }

    private fun recordFrom(o: JSONObject) = RecordEntity(o.getLong("id"), o.getLong("tx"), Source.valueOf(o.getString("s")), o.getString("se"),
        o.getLong("t"), o.getLong("a"), Direction.valueOf(o.getString("d")), Kind.valueOf(o.getString("k")), Channel.valueOf(o.getString("ch")),
        o.optStr("r"), o.optStr("ac"), o.optStr("cp"), o.optLongOrNull("b"), o.getString("h"), o.getString("raw"))
}
