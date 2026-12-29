package com.shubhamy.paisalens.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.shubhamy.paisalens.app
import com.shubhamy.paisalens.core.*
import com.shubhamy.paisalens.data.*
import com.shubhamy.paisalens.ingest.Alerts
import com.shubhamy.paisalens.ingest.PdfText
import com.shubhamy.paisalens.ingest.Reminders
import com.shubhamy.paisalens.ingest.SmsScanner
import com.shubhamy.paisalens.security.DbKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.YearMonth

@OptIn(FlowPreview::class)
class AppViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application.app
    private val repo get() = app.repo
    private val dao get() = repo.dao

    val txns: StateFlow<List<TxnEntity>> = dao.observeAll().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** The user's accounts (stored edits + auto-detected + self IDs), rebuilt when any input changes. */
    private val bookFlow: Flow<AccountBook> = combine(dao.observeAccounts(), dao.observeSelfIds(), dao.observeAccountUsage(), dao.observeAccountTxnCounts(),
        dao.observeCardEvents()) { stored, self, usage, counts, events ->
        AccountBook.build(stored.map { it.toSetting() }, self.mapNotNull { it.toSelfId() },
            AccountDetect.detect(usage.map { it.toUsage() }, counts.associate { it.last4 to (it.n to it.lastSeen) }, events.map { it.toEvent() }))
    }.flowOn(Dispatchers.Default)
    val book: StateFlow<AccountBook> = bookFlow.stateIn(viewModelScope, SharingStarted.Eagerly, AccountBook.EMPTY)
    val selfIds: StateFlow<List<SelfId>> = dao.observeSelfIds().map { l -> l.mapNotNull { it.toSelfId() } }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val views: StateFlow<List<TxnView>> = combine(txns, book) { l, b -> l.map { it.toView(b) } }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val reviews = dao.openReviews().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val budgets = dao.observeBudgets().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val unparsed = dao.observeUnparsed().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val sourceCounts = dao.countsBySource().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Balances, credit cards and upcoming bills, recomputed when any of their inputs change. */
    // From the DAO, not `views` (which starts empty): a paid card must not flash as due on start.
    val money: StateFlow<MoneySnapshot> = combine(dao.observeAll(), dao.observeCardEvents(), dao.observeBalanceRows(),
        dao.observeDismissals(), combine(bookFlow, dao.observeCardBillRaws()) { b, raws -> b to raws }) { t, events, rows, dismissals, (b, raws) ->
        MoneySnapshot.of(t.map { it.toView(b) }, events.map { it.toEvent() }, rows.map { it.toObservation() }, System.currentTimeMillis(),
            dismissals = dismissals.mapNotNull { it.toDismissal() }, book = b, paysCard = AccountRules.cardPayments(raws.map { it.toRow() }, b))
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.Eagerly, MoneySnapshot.EMPTY)

    init {
        // Imports and new messages: the on-device AI looks at new questions in the background.
        viewModelScope.launch { reviews.debounce(2000).collect { judgePairs() } }
        // Skipped occurrences a week past their day are no longer needed.
        viewModelScope.launch(Dispatchers.IO) { runCatching { dao.pruneDismissals(java.time.LocalDate.now().toEpochDay()) } }
        // Once after an upgrade that changed the account rules: existing data is re-derived with them.
        if (app.prefs.accountRulesVersion < AccountRules.VERSION && !app.demoMode) viewModelScope.launch(Dispatchers.IO) {
            runCatching { repo.recomputeAccounts() }.onSuccess { app.prefs.accountRulesVersion = AccountRules.VERSION }
        }
        // Likewise for the payee-name rules: rows saved as "Unknown" are read again.
        if (app.prefs.nameRulesVersion < PayeeName.VERSION && !app.demoMode) viewModelScope.launch(Dispatchers.IO) {
            runCatching { repo.repairNames() }.onSuccess { app.prefs.nameRulesVersion = PayeeName.VERSION }
        }
    }

    // ---- My accounts ----

    /** Every account, card and wallet the app has seen or the user added. */
    /** Null until read; true while the user has saved no account (Home's "My accounts" card says why to). */
    val noStoredAccounts: StateFlow<Boolean?> = dao.observeAccounts().map { it.isEmpty() }.stateIn(viewModelScope, SharingStarted.Eagerly, null)
    val accounts: StateFlow<List<Account>> = book.map { it.accounts }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Names / UPI IDs seen on transfers between the user's own accounts, not saved yet. */
    val selfIdSuggestions: StateFlow<List<SelfId>> = combine(txns, selfIds) { t, saved ->
        SelfIdSuggestions.suggest(t.filter { it.category == Category.TRANSFER }.map { SelfIdSuggestions.Side(it.id, it.direction, listOfNotNull(it.counterparty), it.transferPeerId) }, saved)
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private fun updated(n: Int) = if (n == 0) "Saved" else "Updated $n transaction${if (n == 1) "" else "s"}"

    /** Saves an account's edits and re-derives existing data; the snackbar says how many transactions changed, with Undo. */
    fun saveAccount(s: AccountSetting) = viewModelScope.launch(Dispatchers.IO) {
        val prev = dao.accounts().firstOrNull { it.key == s.key }?.toSetting()
        val n = repo.saveAccount(s)
        _undo.value = UndoAction(updated(n)) { repo.restoreAccount(s.key, prev) }
        Alerts.checkBudgets(app)
    }

    /** Back to auto-detected (drops the stored edits), or removes a manual account. */
    fun forgetAccount(key: String) = viewModelScope.launch(Dispatchers.IO) {
        val prev = dao.accounts().firstOrNull { it.key == key }?.toSetting()
        val n = repo.forgetAccount(key)
        _undo.value = UndoAction(if (prev?.manual == true) "Account removed" else updated(n)) { repo.restoreAccount(key, prev) }
    }

    fun addSelfId(value: String) = viewModelScope.launch(Dispatchers.IO) {
        val kind = SelfId.kindOf(value)
        val v = SelfId.normalize(value, kind) ?: return@launch
        val n = repo.addSelfId(v, kind)
        _undo.value = UndoAction(updated(n)) { repo.removeSelfId(v) }
    }

    fun removeSelfId(s: SelfId) = viewModelScope.launch(Dispatchers.IO) {
        val n = repo.removeSelfId(s.value)
        _undo.value = UndoAction(if (n == 0) "Removed" else updated(n)) { repo.addSelfId(s.value, s.kind) }
    }

    /** The last delete / dismiss, offered as "Undo" in a snackbar for a few seconds. */
    class UndoAction(val message: String, val undo: suspend () -> Unit)

    private val _undo = MutableStateFlow<UndoAction?>(null)
    val undo: StateFlow<UndoAction?> = _undo

    fun undoLast() {
        val u = _undo.value ?: return
        _undo.value = null
        viewModelScope.launch(Dispatchers.IO) { u.undo() }
    }

    fun clearUndo(u: UndoAction) { _undo.compareAndSet(u, null) }

    /** Deletes transactions (with their records); the same SMS or statement row won't bring them back. */
    fun deleteTxns(ids: Collection<Long>) = viewModelScope.launch(Dispatchers.IO) {
        val d = repo.delete(ids) ?: return@launch
        _undo.value = UndoAction(if (d.count == 1) "Transaction deleted" else "${d.count} transactions deleted") { repo.undoDelete(d) }
        Alerts.checkBudgets(app)
    }

    private fun dismiss(d: Dismissal, message: String) = viewModelScope.launch(Dispatchers.IO) {
        val before = dao.dismissal(d.key)
        repo.dismiss(d)
        _undo.value = UndoAction(message) {
            repo.undismiss(d.key)
            before?.toDismissal()?.let { repo.dismiss(it) }
        }
        Reminders.arm(app)
    }

    fun skipOnce(u: UpcomingItem) = dismiss(Dismissals.skip(u, System.currentTimeMillis()), "Skipped ${u.title} this time")
    fun notABill(u: UpcomingItem) = dismiss(Dismissals.notBill(u, System.currentTimeMillis()), "${u.title} won't show in Upcoming")
    fun hideCard(last4: String) = dismiss(Dismissals.hideCard(last4, System.currentTimeMillis()), "Card ••$last4 hidden")
    fun hideAccount(last4: String) = dismiss(Dismissals.hideAccount(last4, System.currentTimeMillis()), "Account ••$last4 hidden")
    fun showAgain(key: String) = viewModelScope.launch(Dispatchers.IO) { repo.undismiss(key) }

    private val _billReminders = MutableStateFlow(app.prefs.billReminders)
    val billReminders: StateFlow<Boolean> = _billReminders
    /** Notification permission was just granted: run today's check again. */
    fun notificationsAllowed() {
        app.prefs.reminderCheckDay = -1
        Reminders.arm(app)
    }

    fun setBillReminders(on: Boolean) {
        app.prefs.billReminders = on
        _billReminders.value = on
        Reminders.arm(app)
    }

    val month = MutableStateFlow(YearMonth.now())

    private val _status = MutableStateFlow<String?>(null)
    val status: StateFlow<String?> = _status
    fun clearStatus() { _status.value = null }

    private val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning

    init {
        // Once after an upgrade that changed the SMS rules: payments the old ones dropped were never saved, so the
        // inbox is read again. Down here because it uses the two flows above.
        if (app.prefs.smsRulesVersion < SmsParser.VERSION && app.prefs.lastSmsScan > 0 && app.prefs.smsEnabled && !app.demoMode &&
            app.checkSelfPermission(android.Manifest.permission.READ_SMS) == android.content.pm.PackageManager.PERMISSION_GRANTED) scanSms()
    }

    fun observeTxn(id: Long) = dao.observe(id)
    fun observeRecords(id: Long) = dao.observeRecords(id)

    fun scanSms(days: Int = 180) = viewModelScope.launch(Dispatchers.IO) {
        if (_scanning.value) return@launch
        _scanning.value = true
        val rules = app.prefs.smsRulesVersion
        try {
            val p = SmsScanner.scanInbox(app, days)
            _status.value = "Scanned ${p.scanned} bank messages · ${p.added} new transactions"
            Alerts.checkBudgets(app)
        } catch (e: SecurityException) {
            _status.value = "SMS permission is off"
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // Caught, so trying the full look back again next time is safe.
            app.prefs.smsRulesVersion = rules
            _status.value = "Couldn't read bank messages. Try Scan again."
        } finally { _scanning.value = false }
    }

    /** A locked PDF statement waiting for its password (banks use DOB or customer id). */
    data class PdfPasswordRequest(val uri: Uri, val accountLast4: String?, val wrongPassword: Boolean)

    private val _pdfPassword = MutableStateFlow<PdfPasswordRequest?>(null)
    val pdfPassword: StateFlow<PdfPasswordRequest?> = _pdfPassword

    fun submitPdfPassword(password: String) {
        val req = _pdfPassword.value ?: return
        _pdfPassword.value = null
        importStatement(req.uri, req.accountLast4, password)
    }

    fun cancelPdfPassword() { _pdfPassword.value = null }

    /** "Which account is this statement for?": asked after the file is read, with the account its header names preselected. */
    data class StatementPick(val uri: Uri, val password: String?, val detectedLast4: String?, val choices: List<Account>, val preselected: Account?)

    private val _statementPick = MutableStateFlow<StatementPick?>(null)
    val statementPick: StateFlow<StatementPick?> = _statementPick

    /** [last4] null = not sure (rows are matched without an account). */
    fun confirmStatementAccount(last4: String?) {
        val p = _statementPick.value ?: return
        _statementPick.value = null
        importStatement(p.uri, last4, p.password, accountChosen = true)
    }

    fun cancelStatementPick() { _statementPick.value = null }

    private suspend fun askAccount(uri: Uri, password: String?, text: String) {
        val choices = repo.loadBook().accounts.filter { it.mine && it.type != AccountType.CREDIT_CARD && it.type != AccountType.DEBIT_CARD }
            .sortedWith(compareByDescending<Account> { it.stored }.thenByDescending { it.txnCount })
        _statementPick.value = StatementPick(uri, password, StatementAccount.last4(text), choices, StatementAccount.preselect(text, choices))
    }

    /**
     * A statement file from a bank or UPI app: PDF (PhonePe, banks), Excel .xlsx (Paytm, banks) or CSV.
     * The format is told from the file's first bytes, since document URIs often carry no extension.
     */
    fun importStatement(uri: Uri, accountLast4: String?, password: String? = null, accountChosen: Boolean = false) = viewModelScope.launch(Dispatchers.IO) {
        var isPdf = false
        try {
            val name = displayName(uri) ?: uri.lastPathSegment?.substringAfterLast('/') ?: "statement"
            // Manual accounts may have 3 to 6 digits; matching uses the last 4.
            val acct = accountLast4?.filter { it.isDigit() }?.takeIf { it.length in 3..6 }?.takeLast(4)
            val bytes = app.contentResolver.openInputStream(uri)?.use { readCapped(it) } ?: run { _status.value = "Couldn't read that file."; return@launch }
            val head = bytes.copyOf(minOf(8, bytes.size))
            val type = app.contentResolver.getType(uri).orEmpty()
            isPdf = PdfText.looksLikePdf(head) || type == "application/pdf"
            // Set for a PDF that didn't read cleanly: the dialog with the masked layout report.
            var pdfIssue: ImportIssue? = null
            val report: StatementImporter.Report = when {
                PdfText.looksLikePdf(head) || (bytes.isEmpty() && type == "application/pdf") -> {
                    when (val r = PdfText.extract(app, bytes, password)) {
                        PdfText.Result.Locked -> { _pdfPassword.value = PdfPasswordRequest(uri, accountLast4, wrongPassword = password != null); return@launch }
                        is PdfText.Result.Failed -> {
                            _importIssue.value = ImportIssue(ImportNotice.UNREADABLE_PDF, emptyList(),
                                LayoutReport.failure(r.stage, r.pages, r.error), null)
                            return@launch
                        }
                        is PdfText.Result.Text -> run {
                            if (!accountChosen) { askAccount(uri, password, r.text); return@launch }
                            PdfStatementParser.parse(name, r.text, acct)
                        }.also {
                            val notice = ImportNotice.message(it)
                            if (notice != null || ImportNotice.needsReport(it)) pdfIssue = ImportIssue(
                                notice.orEmpty(), it.skippedLines + it.statusLines,
                                if (ImportNotice.needsReport(it)) LayoutReport.of(r.text, r.pages, it) else null, null)
                            if (it.records.isEmpty()) { _importIssue.value = pdfIssue; return@launch }
                        }
                    }
                }
                Xlsx.looksLikeOldXls(head) -> {
                    _status.value = "This is an old .xls or a password-protected Excel file. Open it and save it as an unprotected .xlsx or CSV, then import that."
                    return@launch
                }
                Xlsx.looksLikeXlsx(head) -> {
                    val sheets = Xlsx.read(bytes)
                    if (!accountChosen) { askAccount(uri, password, sheets.flatMap { it.rows.take(30) }.joinToString("\n") { it.joinToString(" ") }); return@launch }
                    // Paytm puts a summary sheet before the transactions; use the first sheet with a header row.
                    val reports = sheets.map { StatementImporter.importRows(name, it.rows, acct) }
                    reports.firstOrNull { it.headerFound && it.records.isNotEmpty() } ?: reports.firstOrNull { it.headerFound }
                        ?: run { _status.value = "Couldn't find Date / Debit / Credit columns in this spreadsheet."; return@launch }
                }
                else -> {
                    if (!accountChosen) { askAccount(uri, password, bytes.copyOf(minOf(bytes.size, 8000)).toString(Charsets.UTF_8)); return@launch }
                    val r = StatementImporter.import(name, bytes.toString(Charsets.UTF_8), acct)
                    if (!r.headerFound) { _status.value = "Couldn't find Date / Debit / Credit columns in this file."; return@launch }
                    r
                }
            }
            val res = repo.ingestAll(report.records)
            val added = res[Repository.Outcome.ADDED] ?: 0
            val merged = res[Repository.Outcome.MERGED] ?: 0
            // Rows the user deleted before count as "already there" (same wording as iOS).
            val dup = (res[Repository.Outcome.DUPLICATE] ?: 0) + (res[Repository.Outcome.DELETED] ?: 0)
            val asked = res[Repository.Outcome.ASKED] ?: 0
            val summary = "Imported ${report.records.size} rows: $added new, $merged matched existing, $dup already there" +
                (if (asked > 0) ", $asked to review" else "") + (if (report.skippedRows > 0) " (${report.skippedRows} row${if (report.skippedRows == 1) "" else "s"} skipped)" else "")
            // A bank statement for a known account can be reconciled: keep what it read and offer the report.
            val accountKey = acct?.let { repo.loadBook().find(it)?.key ?: AccountSetting.keyOf(it) }
            val meta = if (accountKey == null) null else StatementImportEntity.of(report, accountKey, name, System.currentTimeMillis())
            val reconcile = if (meta == null) null else Overlay.Reconcile(accountKey!!, meta.fromDay!!, meta.toDay!!, repo.addStatementImport(meta))
            val issue = pdfIssue
            if (issue != null) _importIssue.value = issue.copy(message = "$summary. ${issue.message}".trim(), reconcile = reconcile)
            else if (reconcile != null) _importDone.value = ImportDone(summary, reconcile)
            else _status.value = summary
        } catch (e: Exception) {
            if (isPdf) _importIssue.value = ImportIssue("Couldn't read that file.", emptyList(),
                LayoutReport.failure("import", 0, e.javaClass.simpleName), null)
            else _status.value = "Couldn't read that file."
        }
    }

    private fun displayName(uri: Uri): String? = try {
        app.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    } catch (_: Exception) { null }

    private fun readCapped(input: java.io.InputStream): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            if (out.size() > MAX_STATEMENT_BYTES) throw java.io.IOException("statement too large")
        }
        return out.toByteArray()
    }

    /** The import summary with its "Reconcile" button (bank statements for a known account). */
    data class ImportDone(val message: String, val reconcile: Overlay.Reconcile)

    private val _importDone = MutableStateFlow<ImportDone?>(null)
    val importDone: StateFlow<ImportDone?> = _importDone
    fun clearImportDone() { _importDone.value = null }

    /**
     * A PDF import that needs explaining: what went wrong, the lines left out, and for a statement that
     * didn't read, a masked layout report the user can copy and send to the developer themselves.
     */
    data class ImportIssue(val message: String, val lines: List<String>, val layoutReport: String?, val reconcile: Overlay.Reconcile?)

    private val _importIssue = MutableStateFlow<ImportIssue?>(null)
    val importIssue: StateFlow<ImportIssue?> = _importIssue
    fun clearImportIssue() { _importIssue.value = null }

    // ---- reconciliation ----

    val reconciliations: StateFlow<List<ReconciliationEntity>> = dao.observeReconciliations().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val statementImports: StateFlow<List<StatementImportEntity>> = dao.observeStatementImports().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    /** "accountKey|throughDay" of marks a later change cleared. */
    val clearedMarks: StateFlow<Set<String>> = app.clearedMarks

    /** "Keep" in the report: held for this session only (the stored schema is shared with iOS and has no table for it). */
    private val kept = MutableStateFlow<Set<Long>>(emptySet())
    fun keep(id: Long) { kept.value = kept.value + id }
    fun unkeep(id: Long) { kept.value = kept.value - id }

    /** The live report for one account and period; recomputed when its data changes. */
    fun reconcileReport(o: Overlay.Reconcile): Flow<Reconcile.Report> {
        val zone = java.time.ZoneId.systemDefault()
        val margin = 3 * 86_400_000L
        val from = java.time.LocalDate.ofEpochDay(o.fromDay).atStartOfDay(zone).toInstant().toEpochMilli() - margin
        val to = java.time.LocalDate.ofEpochDay(o.toDay + 1).atStartOfDay(zone).toInstant().toEpochMilli() + margin
        val meta = dao.observeStatementImports().map { l -> l.firstOrNull { it.id == o.importId }?.toMeta() }
        return combine(dao.observeTxnsBetween(from, to), dao.observeRecordsBetween(from, to), dao.openReviews(), combine(bookFlow, meta, kept) { b, m, k -> Triple(b, m, k) }) { t, r, rv, (b, m, k) ->
            val acct = b.byKey(o.accountKey)
            val scope = acct?.let { Reconcile.Scope.of(it, b) } ?: o.accountKey.removePrefix("acct:").let { Reconcile.Scope(o.accountKey, it, b.shortName(it), setOf(it)) }
            Reconcile.report(scope, Reconcile.Period(o.fromDay, o.toDay),
                t.map { Reconcile.Txn(it.id, it.amountPaise, it.direction, it.kind, it.timestamp, it.accountLast4, it.excluded, it.timeKnown) },
                r.map { Reconcile.Rec(it.txnId, it.source, it.sender, it.timestamp, it.amountPaise, it.direction, it.accountLast4, it.balancePaise, it.raw) },
                rv.map { Reconcile.Review(it.id, it.txnId, it.otherTxnId) }, m, k, zone)
        }.flowOn(Dispatchers.Default)
    }

    fun markFailed(id: Long) = viewModelScope.launch(Dispatchers.IO) {
        val prev = repo.markFailed(id) ?: return@launch
        _undo.value = UndoAction("Marked as failed / reversed") { repo.restoreKind(prev) }
    }

    fun moveToAccount(id: Long, last4: String) = viewModelScope.launch(Dispatchers.IO) {
        val prev = repo.moveToAccount(id, last4) ?: return@launch
        _undo.value = UndoAction("Moved to ${repo.loadBook().shortName(last4)}") { repo.moveToAccount(id, prev.accountLast4) }
    }

    /** "Accept difference": an excluded adjustment so the chain closes. */
    fun acceptDifference(r: Reconcile.Report) = viewModelScope.launch(Dispatchers.IO) {
        val b = r.balance ?: return@launch
        val diff = b.differencePaise
        if (diff == 0L) return@launch
        val ts = when (b) {
            is Reconcile.BalanceCheck.FromApp -> b.gap?.atTimestamp ?: b.lastAt
            is Reconcile.BalanceCheck.FromStatement -> java.time.LocalDate.ofEpochDay(r.throughDay).atTime(StatementImporter.STATEMENT_HOUR, 0)
                .atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        }
        val id = repo.addAdjustment(r.scope.last4, diff, ts)
        _undo.value = UndoAction("Adjustment of ${Amounts.format(kotlin.math.abs(diff))} added") { repo.delete(listOf(id)) }
    }

    /** "Add manually" for a skipped statement row. */
    fun addStatementRow(r: Reconcile.Report, line: String, day: Long, amountPaise: Long, direction: Direction) = viewModelScope.launch(Dispatchers.IO) {
        val s = r.statement ?: return@launch
        val out = repo.addStatementRow(s.fileName, r.scope.last4, day, amountPaise, direction, line)
        _status.value = when (out) {
            Repository.Outcome.MERGED -> "Row added and matched to an existing transaction"
            Repository.Outcome.ASKED -> "Row added; please confirm whether it's the same payment as another one"
            Repository.Outcome.DUPLICATE, Repository.Outcome.DELETED -> "This row is already there"
            else -> "Row added"
        }
    }

    fun markReconciled(r: Reconcile.Report) = viewModelScope.launch(Dispatchers.IO) {
        repo.markReconciled(r.scope.key, r.throughDay, r.closingPaise)
        app.updateClearedMarks { s -> s.filterNot { it.startsWith(r.scope.key + "|") }.toSet() }
    }

    fun unmarkReconciled(key: String, day: Long) = viewModelScope.launch(Dispatchers.IO) { repo.unmarkReconciled(key, day) }
    fun dismissClearedNote(note: String) = app.updateClearedMarks { it - note }

    // ---- on-device AI ----

    private val _aiStatus = MutableStateFlow(AiStatus.UNAVAILABLE)
    val aiStatus: StateFlow<AiStatus> = _aiStatus
    private val _aiEnabled = MutableStateFlow(app.prefs.aiEnabled)
    val aiEnabled: StateFlow<Boolean> = _aiEnabled
    /** Transactions with a record read by on-device AI (the "AI" badge). */
    val aiTxnIds: StateFlow<Set<Long>> = dao.observeAiTxnIds().map { it.toSet() }.stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())
    val aiHashes: StateFlow<Set<String>> = dao.observeAiHashes().map { it.toSet() }.stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    fun refreshAiStatus() = viewModelScope.launch(Dispatchers.IO) { _aiStatus.value = app.aiReader.status() }
    fun setAiEnabled(on: Boolean) {
        app.prefs.aiEnabled = on; _aiEnabled.value = on
        if (on) judgePairs() else aiPairs.reset()
    }
    fun downloadAiModel() = viewModelScope.launch(Dispatchers.IO) {
        _aiStatus.value = AiStatus.DOWNLOADING
        app.aiReader.requestDownload()
        _aiStatus.value = app.aiReader.status()
    }

    // ---- "Why this?" (docs/specs/explain-transaction.md) ----

    private val _whyExpanded = MutableStateFlow(!app.demoMode && app.prefs.whyExpanded)
    val whyExpanded: StateFlow<Boolean> = _whyExpanded
    fun setWhyExpanded(on: Boolean) {
        _whyExpanded.value = on
        if (!app.demoMode) app.prefs.whyExpanded = on
    }

    /** Emits when anything an explanation or a duplicate check is made from changes. */
    private fun explainInputs(id: Long): Flow<Unit> = combine(
        combine(dao.observeAll(), dao.observeRecords(id), dao.openReviews(), bookFlow) { _, _, _, _ -> },
        combine(dao.observeReconciliations(), dao.observeStatementImports(), dao.observeAiHashes(), dao.observeMergeReasons()) { _, _, _, _ -> },
    ) { _, _ -> }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun explain(id: Long): Flow<List<ExplainLine>> = explainInputs(id).mapLatest { repo.explain(id) }.flowOn(Dispatchers.IO)

    @OptIn(ExperimentalCoroutinesApi::class)
    fun duplicateCheck(id: Long): Flow<DuplicateCheck> = explainInputs(id).mapLatest { repo.checkDuplicates(id) }.flowOn(Dispatchers.IO)

    /** Null when the model is off, failed or said something the lines don't. */
    suspend fun summarise(lines: List<ExplainLine>): String? =
        withContext(Dispatchers.IO) { ExplainSummary.make(lines, app.aiReader) }.takeIf { _aiEnabled.value }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun pairHints(id: Long, others: List<Long>): Flow<Map<Long, AiPairHint>> = aiPairs.hints.mapLatest { repo.pairHints(id, others, it) }.flowOn(Dispatchers.IO)

    suspend fun askPairs(id: Long, others: List<Long>) = withContext(Dispatchers.IO) {
        if (_aiEnabled.value) for (o in others) repo.pairQuestion(id, o)?.let { aiPairs.ask(it, app.aiReader) }
    }

    /** "Same payment — combine": [keep] is the transaction on screen. */
    fun combinePayments(keep: Long, other: Long) = viewModelScope.launch(Dispatchers.IO) {
        val u = repo.combine(keep, other) ?: return@launch
        _undo.value = UndoAction("Combined into one payment") {
            _status.value = if (repo.undoMerges(u)) "Merge undone" else "Couldn't undo"
        }
        Alerts.checkBudgets(app)
    }

    fun keepSeparate(a: Long, b: Long) = viewModelScope.launch(Dispatchers.IO) {
        repo.keepSeparate(a, b)
        _status.value = "Kept as separate payments"
    }

    /** Debug demo: open the duplicate check of the transaction shown next. */
    val demoCheckSheet = MutableStateFlow(false)

    /** Debug demo: the seeded transaction `-e PLOpen why:<which>` / `dup:<which>` is about. */
    suspend fun demoSubject(which: String): Long? {
        if (!app.demoMode) return null
        val paise = when (which) { "merged" -> 1_849_00L; "transfer" -> 10_000_00L; "bill" -> 18_240_50L; "found" -> 529_00L; "none" -> 388_00L; else -> return null }
        return withContext(Dispatchers.IO) { dao.all().filter { it.amountPaise == paise && it.direction == Direction.DEBIT }.maxByOrNull { it.timestamp }?.id }
    }

    // ---- duplicates (docs/specs/smarter-duplicates.md) ----

    /** The second opinion on open "Same payment?" questions: orders them and adds a hint, never answers. */
    private val aiPairs = AiPairQueue(CoroutineScope(viewModelScope.coroutineContext + Dispatchers.IO))
    val aiPairsRunning: StateFlow<Boolean> = aiPairs.isRunning
    @OptIn(ExperimentalCoroutinesApi::class)
    val reviewHints: StateFlow<Map<Long, AiPairHint>> by lazy {
        combine(reviews, aiPairs.hints) { r, h -> r to h }.mapLatest { (r, h) -> repo.hintsFor(r, h) }
            .flowOn(Dispatchers.IO).stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())
    }

    fun judgePairs() { if (_aiEnabled.value) aiPairs.run(app.aiReader) { repo.pairQuestions() } }
    fun cancelPairs() = aiPairs.cancel()

    /** The last "Check for duplicates" result, shown where it was asked for. */
    private val _scanResult = MutableStateFlow<String?>(null)
    val scanResult: StateFlow<String?> = _scanResult

    /** Asks about new suspects and merges only balance-proven ones. */
    fun checkForDuplicates() = viewModelScope.launch(Dispatchers.IO) {
        val r = repo.findDuplicates()
        var text = if (r.found == 0) "No new possible duplicates found" else "${r.found} possible duplicate${if (r.found == 1) "" else "s"} found"
        if (r.merged > 0) text += " · ${r.merged} merged (same balance)"
        _scanResult.value = text
        val undo = r.undo
        if (undo == null) _status.value = text
        else _undo.value = UndoAction(text) {
            if (repo.undoMerges(undo)) { _scanResult.value = "Merge undone: kept as separate payments"; _status.value = "Merge undone" }
            else _status.value = "Couldn't undo"
        }
        judgePairs()
    }

    /** Wipe / restore: hints and results about the old data are dropped. */
    private fun resetDuplicates() { aiPairs.reset(); _scanResult.value = null }

    /** One skipped message's AI result, shown as a preview until the user adds or dismisses it. */
    sealed interface AiResult {
        data object Reading : AiResult
        data class Read(val record: ParsedRecord, val preview: String) : AiResult
        data class Rejected(val reason: String) : AiResult
    }

    private val _aiResults = MutableStateFlow<Map<Long, AiResult>>(emptyMap())
    val aiResults: StateFlow<Map<Long, AiResult>> = _aiResults
    /** "12 of 40" while Read all runs; null otherwise. */
    private val _aiProgress = MutableStateFlow<Pair<Int, Int>?>(null)
    val aiProgress: StateFlow<Pair<Int, Int>?> = _aiProgress
    private var aiJob: kotlinx.coroutines.Job? = null

    private suspend fun readOne(u: UnparsedEntity) {
        _aiResults.value = _aiResults.value + (u.id to AiResult.Reading)
        val c = app.aiReader.read(u.body, u.sender, u.timestamp)
        val res = if (c == null) AiResult.Rejected("The on-device model couldn't read this one")
        else when (val v = AiValidation.validate(c, u.body, u.sender, u.timestamp, u.rawHash)) {
            is AiValidation.Result.Accepted -> AiResult.Read(v.record, AiValidation.preview(v.record, v.record.accountLast4?.let { repo.loadBook().shortName(it) }))
            is AiValidation.Result.Rejected -> AiResult.Rejected(v.reason.label)
        }
        _aiResults.value = _aiResults.value + (u.id to res)
    }

    fun readWithAi(u: UnparsedEntity) {
        if (aiJob?.isActive == true) return
        aiJob = viewModelScope.launch(Dispatchers.IO) { readOne(u) }
    }

    /** Sequential, cancellable, with progress. Messages already read are skipped. */
    fun readAllWithAi(list: List<UnparsedEntity>) {
        if (aiJob?.isActive == true) return
        val todo = list.filter { _aiResults.value[it.id] !is AiResult.Read }
        aiJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                todo.forEachIndexed { i, u -> _aiProgress.value = i to todo.size; readOne(u) }
            } finally {
                _aiProgress.value = null
                _aiResults.value = _aiResults.value.filterValues { it != AiResult.Reading }
            }
        }
    }

    fun cancelAi() { aiJob?.cancel() }

    /** Add: nothing is added without this tap. [edited] = the user's corrections. */
    fun addAiRead(id: Long, edited: ParsedRecord? = null) = viewModelScope.launch(Dispatchers.IO) {
        val r = edited ?: (_aiResults.value[id] as? AiResult.Read)?.record ?: return@launch
        val out = repo.addAiRead(r, id)
        _aiResults.value = _aiResults.value - id
        _status.value = when (out) {
            Repository.Outcome.MERGED, Repository.Outcome.LINKED -> "Added and matched to an existing transaction"
            Repository.Outcome.DUPLICATE, Repository.Outcome.DELETED -> "Already there"
            Repository.Outcome.ASKED -> "Added; please confirm whether it's the same payment as another one"
            else -> "Added (${Amounts.format(r.amountPaise)})"
        }
        Alerts.checkBudgets(app)
    }

    fun notATransaction(id: Long) = viewModelScope.launch(Dispatchers.IO) {
        dao.dismissUnparsed(id)
        _aiResults.value = _aiResults.value - id
    }

    private val _importing = MutableStateFlow(false)
    val importing: StateFlow<Boolean> = _importing

    /**
     * Google Takeout mail export (.mbox, or the .zip Takeout delivers). Streamed message by
     * message; only bank alerts and order confirmations are kept, everything else is dropped.
     */
    fun importMbox(uri: Uri) = viewModelScope.launch(Dispatchers.IO) {
        if (_importing.value) return@launch
        _importing.value = true
        _status.value = "Reading emails…"
        var read = 0
        val found = mutableListOf<ParsedRecord>()
        val totals = mutableMapOf<Repository.Outcome, Int>()
        suspend fun flushBatch() {
            if (found.isEmpty()) return
            repo.ingestAll(found).forEach { (k, v) -> totals[k] = (totals[k] ?: 0) + v }
            found.clear()
        }
        try {
            val input = app.contentResolver.openInputStream(uri)?.buffered() ?: throw java.io.IOException("unreadable")
            input.use { stream ->
                stream.mark(4)
                val zip = stream.read() == 'P'.code && stream.read() == 'K'.code
                stream.reset()
                suspend fun readMbox(s: java.io.InputStream) {
                    // Parsed as they stream past: only the few matching records are kept in memory.
                    Mbox.read(s.bufferedReader(Charsets.UTF_8)) { e ->
                        read++
                        EmailParser.parse(e.from, e.subject, e.body, e.dateMs ?: System.currentTimeMillis())?.let { found += it }
                        if (read % 200 == 0) _status.value = "Reading emails… $read"
                    }
                    flushBatch()
                }
                if (zip) {
                    val z = java.util.zip.ZipInputStream(stream)
                    while (true) {
                        val entry = z.nextEntry ?: break
                        if (!entry.isDirectory && entry.name.endsWith(".mbox", ignoreCase = true)) readMbox(object : java.io.FilterInputStream(z) { override fun close() {} })
                    }
                } else readMbox(stream)
            }
            val kept = totals.values.sum()
            val added = totals[Repository.Outcome.ADDED] ?: 0
            val matched = (totals[Repository.Outcome.MERGED] ?: 0) + (totals[Repository.Outcome.LINKED] ?: 0)
            val dup = (totals[Repository.Outcome.DUPLICATE] ?: 0) + (totals[Repository.Outcome.DELETED] ?: 0)
            _status.value = if (read == 0) "No emails found. Pick the .mbox file (or the Takeout .zip)."
                else "Read $read emails · $kept bank alerts and orders: $added new, $matched matched existing, $dup already there"
            Alerts.checkBudgets(app)
        } catch (e: Exception) {
            _status.value = "Couldn't read that file."
        } finally { _importing.value = false }
    }

    fun importOrderText(text: String) = viewModelScope.launch(Dispatchers.IO) {
        val r = OrderParser.parse(text, System.currentTimeMillis())
        _status.value = if (r == null) "Couldn't find a shop name and order total in the shared text." else {
            when (repo.ingest(r)) {
                Repository.Outcome.MERGED -> "Order linked to its payment"
                Repository.Outcome.DUPLICATE, Repository.Outcome.DELETED -> "This order is already added"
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
            repo.onDataReplaced()
            resetDuplicates()
            // An older backup has no card events: let the next SMS scan look back for them again.
            app.prefs.cardsBackfilled = false
            // An older backup may hold rows without a payee name.
            runCatching { repo.repairNames() }
            // Restored accounts / self IDs apply to the restored transactions.
            runCatching { repo.recomputeAccounts() }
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
        resetDuplicates()
        app.closeDb()
        app.deleteDatabase(AppDatabase.NAME)
        DbKey.destroy(app)
        app.prefs.clear()
        ShareFiles.clean(app, all = true)
        withContext(Dispatchers.Main) { onDone() }
    }

    private companion object {
        const val MAX_STATEMENT_BYTES = 40 * 1024 * 1024
    }
}
