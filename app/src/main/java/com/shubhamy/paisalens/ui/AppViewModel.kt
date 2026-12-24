package com.shubhamy.paisalens.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.shubhamy.paisalens.app
import com.shubhamy.paisalens.core.*
import com.shubhamy.paisalens.data.*
import com.shubhamy.paisalens.ingest.Alerts
import com.shubhamy.paisalens.ingest.SmsScanner
import com.shubhamy.paisalens.security.DbKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.YearMonth

class AppViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application.app
    private val repo get() = app.repo
    private val dao get() = repo.dao

    val txns: StateFlow<List<TxnEntity>> = dao.observeAll().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val views: StateFlow<List<TxnView>> = txns.map { l -> l.map { it.toView() } }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val reviews = dao.openReviews().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val budgets = dao.observeBudgets().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val unparsed = dao.observeUnparsed().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val sourceCounts = dao.countsBySource().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val month = MutableStateFlow(YearMonth.now())

    private val _status = MutableStateFlow<String?>(null)
    val status: StateFlow<String?> = _status
    fun clearStatus() { _status.value = null }

    private val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning

    fun observeTxn(id: Long) = dao.observe(id)
    fun observeRecords(id: Long) = dao.observeRecords(id)

    fun scanSms(days: Int = 180) = viewModelScope.launch(Dispatchers.IO) {
        if (_scanning.value) return@launch
        _scanning.value = true
        try {
            val p = SmsScanner.scanInbox(app, days)
            _status.value = "Scanned ${p.scanned} bank messages · ${p.added} new transactions"
            Alerts.checkBudgets(app)
        } catch (e: SecurityException) {
            _status.value = "SMS permission is off"
        } finally { _scanning.value = false }
    }

    fun importStatement(uri: Uri, accountLast4: String?) = viewModelScope.launch(Dispatchers.IO) {
        try {
            val name = uri.lastPathSegment?.substringAfterLast('/') ?: "statement.csv"
            val lower = name.lowercase()
            val type = app.contentResolver.getType(uri).orEmpty()
            if (lower.endsWith(".pdf") || type == "application/pdf") {
                _status.value = "PDF statements are coming soon. Export the statement as CSV/Excel from your bank or app and import that."
                return@launch
            }
            val text = app.contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
            val report = StatementImporter.import(name, text, accountLast4?.takeIf { it.length in 3..4 })
            if (!report.headerFound) { _status.value = "Couldn't find Date / Debit / Credit columns in this file."; return@launch }
            val res = repo.ingestAll(report.records)
            val added = res[Repository.Outcome.ADDED] ?: 0
            val merged = res[Repository.Outcome.MERGED] ?: 0
            val dup = res[Repository.Outcome.DUPLICATE] ?: 0
            val asked = res[Repository.Outcome.ASKED] ?: 0
            _status.value = "Imported ${report.records.size} rows: $added new, $merged matched existing, $dup already there" +
                (if (asked > 0) ", $asked to review" else "") + (if (report.skippedRows > 0) " (${report.skippedRows} rows skipped)" else "")
        } catch (e: Exception) {
            _status.value = "Couldn't read that file."
        }
    }

    fun importOrderText(text: String) = viewModelScope.launch(Dispatchers.IO) {
        val r = OrderParser.parse(text, System.currentTimeMillis())
        _status.value = if (r == null) "Couldn't find a shop name and order total in the shared text." else {
            when (repo.ingest(r)) {
                Repository.Outcome.MERGED -> "Order linked to its payment"
                Repository.Outcome.DUPLICATE -> "This order is already added"
                Repository.Outcome.ASKED -> "Order added; please confirm which payment it belongs to"
                else -> "Order added (${Amounts.format(r.amountPaise)} at ${r.counterparty})"
            }
        }
    }

    fun addManual(amountPaise: Long, direction: Direction, who: String, ts: Long) = viewModelScope.launch(Dispatchers.IO) {
        val raw = "manual|$amountPaise|$direction|$who|$ts|${System.nanoTime()}"
        repo.ingest(ParsedRecord(Source.MANUAL, "you", ts, amountPaise, direction, Kind.PAYMENT, Channel.OTHER, null, null, who.ifBlank { null }, null, raw.sha256(), "Added by you: $who"))
    }

    fun setCategory(id: Long, c: Category, all: Boolean) = viewModelScope.launch(Dispatchers.IO) { repo.setCategory(id, c, all) }
    fun setExcluded(id: Long, x: Boolean) = viewModelScope.launch(Dispatchers.IO) { repo.setExcluded(id, x) }
    fun setNote(id: Long, n: String) = viewModelScope.launch(Dispatchers.IO) { repo.setNote(id, n) }
    fun unmerge(recordId: Long) = viewModelScope.launch(Dispatchers.IO) { repo.unmerge(recordId) }
    fun resolve(r: ReviewEntity, accept: Boolean) = viewModelScope.launch(Dispatchers.IO) { repo.resolveReview(r, accept) }
    fun dismissUnparsed(id: Long) = viewModelScope.launch(Dispatchers.IO) { dao.dismissUnparsed(id) }
    fun setBudget(c: Category?, paise: Long?) = viewModelScope.launch(Dispatchers.IO) { repo.setBudget(c, paise); Alerts.checkBudgets(app) }

    suspend fun txnById(id: Long) = withContext(Dispatchers.IO) { dao.get(id) }

    fun exportBackup(uri: Uri, pass: CharArray) = viewModelScope.launch(Dispatchers.IO) {
        _status.value = try {
            app.contentResolver.openOutputStream(uri)?.use { Backup.export(app.db, pass, it) }
            "Encrypted backup saved. Keep the passphrase safe: without it the file can't be opened."
        } catch (e: Exception) { "Backup failed" } finally { pass.fill(' ') }
    }

    fun restoreBackup(uri: Uri, pass: CharArray) = viewModelScope.launch(Dispatchers.IO) {
        _status.value = try {
            app.contentResolver.openInputStream(uri)?.use { Backup.restore(app.db, pass, it) }
            "Backup restored"
        } catch (e: Backup.WrongPassphrase) { "Wrong passphrase or not a Paisa Lens backup" }
        catch (e: Exception) { "Restore failed" } finally { pass.fill(' ') }
    }

    fun exportPdf(uri: Uri, m: YearMonth) = viewModelScope.launch(Dispatchers.IO) {
        _status.value = try {
            app.contentResolver.openOutputStream(uri)?.use { PdfReport.write(m, views.value, it) }
            "Report saved"
        } catch (e: Exception) { "Couldn't save the report" }
    }

    /** Deletes the database, its key and settings. The app restarts at onboarding. */
    fun wipeAll(onDone: () -> Unit) = viewModelScope.launch(Dispatchers.IO) {
        app.closeDb()
        app.deleteDatabase(AppDatabase.NAME)
        DbKey.destroy(app)
        app.prefs.clear()
        withContext(Dispatchers.Main) { onDone() }
    }
}
