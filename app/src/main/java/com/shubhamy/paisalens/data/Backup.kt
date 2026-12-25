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

    private fun recordFrom(o: JSONObject) = RecordEntity(o.getLong("id"), o.getLong("tx"), Source.valueOf(o.getString("s")), o.getString("se"),
        o.getLong("t"), o.getLong("a"), Direction.valueOf(o.getString("d")), Kind.valueOf(o.getString("k")), Channel.valueOf(o.getString("ch")),
        o.optStr("r"), o.optStr("ac"), o.optStr("cp"), o.optLongOrNull("b"), o.getString("h"), o.getString("raw"))
}
