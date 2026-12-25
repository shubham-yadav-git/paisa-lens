package com.shubhamy.paisalens.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.shubhamy.paisalens.core.*

/** The user's accounts, for names in rows and "Not mine" markers without threading them through every screen. */
val LocalAccountBook = staticCompositionLocalOf { AccountBook.EMPTY }

fun AccountType.icon(): ImageVector = when (this) {
    AccountType.CREDIT_CARD, AccountType.DEBIT_CARD -> Icons.Default.CreditCard
    AccountType.WALLET -> Icons.Default.AccountBalanceWallet
    AccountType.MEAL_CARD -> Icons.Default.Restaurant
    AccountType.LOAN -> Icons.Default.RequestQuote
    else -> Icons.Default.AccountBalance
}

/** My accounts: every account the app has seen, grouped, plus "You" (own names and UPI IDs). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AccountsScreen(vm: AppViewModel, open: (Overlay) -> Unit) {
    val accounts by vm.accounts.collectAsState()
    val selfIds by vm.selfIds.collectAsState()
    val suggestions by vm.selfIdSuggestions.collectAsState()
    val marks by vm.reconciliations.collectAsState()
    val cleared by vm.clearedMarks.collectAsState()
    val now = remember { System.currentTimeMillis() }
    var newId by remember { mutableStateOf("") }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)) {
        item {
            Text("Tell Paisa Lens which accounts are yours and what they are. Transfers between your accounts, card bill payments and wallet top-ups then aren't counted as spending, and a family member's account can be left out.",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            OutlinedButton(onClick = { open(Overlay.AccountEdit(null)) }, modifier = Modifier.padding(top = 12.dp)) {
                Icon(Icons.Default.Add, null); Spacer(Modifier.width(8.dp)); Text("Add account")
            }
        }
        if (accounts.isEmpty()) item { EmptyState("No accounts yet", "Accounts show up from bank SMS, statements and card alerts. You can also add one.") }
        val groups = accounts.groupBy { it.group }
        for (g in AccountGroup.entries) {
            val list = groups[g] ?: continue
            item(key = "g:${g.name}") { SectionTitle(g.label) }
            items(list.sortedByDescending { it.txnCount }, key = { it.key }) { a ->
                AccountRow(a, now, accounts.firstOrNull { it.key == a.linkedTo }?.shortName ?: a.linkedTo?.removePrefix("acct:")?.let { "••$it" },
                    reconciledLine(a.key, marks, cleared)) { open(Overlay.AccountEdit(a.key)) }
            }
        }

        item(key = "you") {
            SectionTitle("You")
            Text("Your names as banks print them and your UPI IDs. Money to or from these is a transfer between your own accounts, not spending or income.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
                selfIds.forEach { s ->
                    InputChip(selected = true, onClick = { vm.removeSelfId(s) }, label = { Text(s.value) },
                        leadingIcon = { Icon(if (s.kind == SelfIdKind.VPA) Icons.Default.AlternateEmail else Icons.Default.Person, null, Modifier.size(18.dp)) },
                        trailingIcon = { Icon(Icons.Default.Close, "Remove ${s.value}", Modifier.size(18.dp)) })
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
                OutlinedTextField(newId, { newId = it.take(60) }, Modifier.weight(1f), singleLine = true,
                    label = { Text("Name or UPI ID") }, placeholder = { Text("e.g. S YADAV or name@okhdfc") })
                IconButton(enabled = newId.isNotBlank(), onClick = { vm.addSelfId(newId); newId = "" }) { Icon(Icons.Default.Add, "Add") }
            }
            if (suggestions.isNotEmpty()) {
                Text("Seen on transfers between your accounts:", style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(top = 8.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    suggestions.forEach { s ->
                        SuggestionChip(onClick = { vm.addSelfId(s.value) }, label = { Text("+ ${s.value}") })
                    }
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun AccountRow(a: Account, now: Long, linkedName: String?, reconciled: String?, onClick: () -> Unit) {
    ListItem(
        modifier = Modifier.clickable(onClickLabel = "Edit", onClick = onClick),
        leadingContent = { RoundIcon(a.type.icon()) },
        headlineContent = {
            Text(if (a.nickname != null) a.fullName else a.plainName, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        },
        supportingContent = { Column {
            Text(buildString {
                append(a.type.label)
                linkedName?.let { append(" · counts under $it") }
                append(" · ${a.txnCount} transaction${if (a.txnCount == 1) "" else "s"}")
                a.lastSeen?.let { append(" · last seen ${Balances.age(it, now)}") }
                if (a.manual) append(" · added by you")
            }, maxLines = 2)
            reconciled?.let { Text(it, style = MaterialTheme.typography.labelMedium, color = if (it.startsWith("✓")) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.tertiary) }
        } },
        trailingContent = { Icon(Icons.Default.ChevronRight, null) },
    )
}

/** Edit one account ([key] null = add a manual account). */
@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
fun AccountEditScreen(vm: AppViewModel, key: String?, open: (Overlay) -> Unit, close: () -> Unit) {
    val accounts by vm.accounts.collectAsState()
    val existing = accounts.firstOrNull { it.key == key }
    if (key != null && existing == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        return
    }
    var last4 by remember(key) { mutableStateOf(existing?.last4 ?: "") }
    var nickname by remember(key) { mutableStateOf(existing?.nickname ?: "") }
    var type by remember(key) { mutableStateOf(existing?.type ?: AccountType.SAVINGS) }
    var bank by remember(key) { mutableStateOf(existing?.bank ?: "") }
    var mine by remember(key) { mutableStateOf(existing?.mine ?: true) }
    var linkedTo by remember(key) { mutableStateOf(existing?.linkedTo) }
    var bankMenu by remember { mutableStateOf(false) }
    var linkMenu by remember { mutableStateOf(false) }
    val adding = key == null
    val validLast4 = last4.length in 3..6 && last4.all(Char::isDigit) && (!adding || accounts.none { Matcher.sameAccount(it.last4, last4) && it.last4.length == last4.length })
    val parents = accounts.filter { it.key != key && it.mine && (it.type == AccountType.SAVINGS || it.type == AccountType.CURRENT || it.type == AccountType.OTHER) }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        if (existing != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                RoundIcon(existing.type.icon())
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(existing.fullName, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    Text("${existing.txnCount} transaction${if (existing.txnCount == 1) "" else "s"}" + if (existing.stored) "" else " · detected automatically",
                        style = MaterialTheme.typography.bodySmall)
                }
            }
            val imports by vm.statementImports.collectAsState()
            val marks by vm.reconciliations.collectAsState()
            val cleared by vm.clearedMarks.collectAsState()
            var pickPeriod by remember { mutableStateOf(false) }
            reconciledLine(existing.key, marks, cleared)?.let { line ->
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
                    Text(line, style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f),
                        color = if (line.startsWith("✓")) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.tertiary)
                    if (!line.startsWith("✓")) cleared.filter { it.startsWith(existing.key + "|") }.forEach { n -> TextButton(onClick = { vm.dismissClearedNote(n) }) { Text("OK") } }
                }
            }
            Row {
                TextButton(onClick = { open(Overlay.Drill(TxnFilter.account(existing.last4, existing.shortName))) }) { Text("See transactions") }
                TextButton(onClick = { pickPeriod = true }) { Icon(Icons.Default.FactCheck, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Reconcile…") }
            }
            if (pickPeriod) ReconcilePickDialog(existing.key, imports, onDismiss = { pickPeriod = false }) { pickPeriod = false; open(it) }
        } else {
            Text("Add an account you'll import statements for. Use the last digits of the account number (3 to 6).", style = MaterialTheme.typography.bodyMedium)
            OutlinedTextField(last4, { if (it.length <= 6 && it.all(Char::isDigit)) last4 = it }, Modifier.fillMaxWidth().padding(top = 8.dp),
                label = { Text("Last digits") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                isError = last4.isNotEmpty() && !validLast4, supportingText = { if (last4.isNotEmpty() && !validLast4) Text("3 to 6 digits, not already in your list") })
        }

        OutlinedTextField(nickname, { nickname = it.take(AccountSetting.MAX_NICKNAME) }, Modifier.fillMaxWidth().padding(top = 8.dp),
            label = { Text("Nickname") }, placeholder = { Text("e.g. Salary account, Mom's card") }, singleLine = true,
            supportingText = { Text("${nickname.length}/${AccountSetting.MAX_NICKNAME}") })

        SectionTitle("Type")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AccountType.entries.forEach { t ->
                FilterChip(selected = type == t, onClick = { type = t; if (t != AccountType.DEBIT_CARD) linkedTo = null }, label = { Text(t.label) },
                    leadingIcon = if (type == t) { { Icon(Icons.Default.Check, null, Modifier.size(18.dp)) } } else null)
            }
        }
        if (existing != null && existing.stored && existing.type != existing.guessedType) {
            Text("Detected as ${existing.guessedType.label}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }

        SectionTitle("Bank")
        ExposedDropdownMenuBox(expanded = bankMenu, onExpandedChange = { bankMenu = it }) {
            OutlinedTextField(bank, { bank = it.take(30) }, Modifier.fillMaxWidth().menuAnchor(ExposedDropdownMenuAnchorType.PrimaryEditable), singleLine = true,
                label = { Text("Bank or issuer") }, trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(bankMenu) })
            ExposedDropdownMenu(expanded = bankMenu, onDismissRequest = { bankMenu = false }) {
                (Banks.known + "Other").forEach { b -> DropdownMenuItem(text = { Text(b) }, onClick = { bank = b; bankMenu = false }) }
            }
        }

        SectionTitle("Whose is it?")
        listOf(true to "This is my account", false to "Not mine").forEach { (v, label) ->
            Row(Modifier.fillMaxWidth().selectable(selected = mine == v, role = Role.RadioButton, onClick = { mine = v }).padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                RadioButton(selected = mine == v, onClick = null)
                Spacer(Modifier.width(8.dp))
                Column {
                    Text(label)
                    Text(if (v) "Counted in your spending, income and balances." else "A family member's account whose SMS reach this phone. Its transactions stay listed here but aren't counted anywhere.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }

        if (type == AccountType.DEBIT_CARD) {
            SectionTitle("Linked to account")
            Text("The bank account this card draws from. Its spends then count under that account, and a card SMS and the account's statement row for the same payment become one.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            ExposedDropdownMenuBox(expanded = linkMenu, onExpandedChange = { linkMenu = it }, modifier = Modifier.padding(top = 8.dp)) {
                OutlinedTextField(parents.firstOrNull { it.key == linkedTo }?.fullName ?: "Not linked", {}, Modifier.fillMaxWidth().menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable),
                    readOnly = true, label = { Text("Account") }, trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(linkMenu) })
                ExposedDropdownMenu(expanded = linkMenu, onDismissRequest = { linkMenu = false }) {
                    DropdownMenuItem(text = { Text("Not linked") }, onClick = { linkedTo = null; linkMenu = false })
                    parents.forEach { p -> DropdownMenuItem(text = { Text(p.fullName) }, onClick = { linkedTo = p.key; linkMenu = false }) }
                }
            }
        }

        Button(enabled = !adding || validLast4, modifier = Modifier.fillMaxWidth().padding(top = 24.dp), onClick = {
            val l4 = existing?.last4 ?: last4
            vm.saveAccount(AccountSetting(existing?.key ?: AccountSetting.keyOf(l4), l4, bank.trim().ifEmpty { null }?.takeIf { it != "Other" }, type,
                nickname.trim().ifEmpty { null }, mine, linkedTo.takeIf { type == AccountType.DEBIT_CARD }, manual = existing?.manual ?: true,
                createdAt = existing?.createdAt ?: 0))
            close()
        }) { Text(if (adding) "Add account" else "Save") }

        if (existing != null && existing.manual && existing.txnCount == 0) {
            OutlinedButton(onClick = { vm.forgetAccount(existing.key); close() }, modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
                Icon(Icons.Default.Delete, null); Spacer(Modifier.width(8.dp)); Text("Delete account")
            }
        } else if (existing != null && existing.stored && !existing.manual) {
            TextButton(onClick = { vm.forgetAccount(existing.key); close() }, modifier = Modifier.padding(top = 8.dp)) { Text("Reset to detected") }
        }
        if (existing != null && !existing.manual) Text("Accounts with transactions can't be deleted; mark them \"Not mine\" to leave them out.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
    }
}

/** After a statement file is read: which account it belongs to (preselected from the file's header when it names one). */
@Composable
fun StatementAccountDialog(vm: AppViewModel) {
    val p by vm.statementPick.collectAsState()
    val pick = p ?: return
    // "" = not sure; "other" = typed digits; else an account key.
    var choice by remember(pick) { mutableStateOf(pick.preselected?.key ?: if (pick.detectedLast4 != null) "other" else "") }
    var other by remember(pick) { mutableStateOf(if (pick.preselected == null) pick.detectedLast4 ?: "" else "") }
    AlertDialog(
        onDismissRequest = vm::cancelStatementPick,
        title = { Text("Which account is this statement for?") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                pick.detectedLast4?.let { Text("The file names an account ending $it.", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(bottom = 8.dp)) }
                @Composable fun option(k: String, label: String, sub: String? = null) {
                    Row(Modifier.fillMaxWidth().selectable(selected = choice == k, role = Role.RadioButton, onClick = { choice = k }).padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = choice == k, onClick = null)
                        Spacer(Modifier.width(8.dp))
                        Column { Text(label); sub?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) } }
                    }
                }
                pick.choices.forEach { a -> option(a.key, a.fullName, a.type.label) }
                option("other", "Other account…")
                if (choice == "other") OutlinedTextField(other, { if (it.length <= 6 && it.all(Char::isDigit)) other = it }, Modifier.fillMaxWidth(),
                    label = { Text("Last 4 digits") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                option("", "Not sure", "Rows are matched without an account")
            }
        },
        confirmButton = {
            TextButton(enabled = choice != "other" || other.length in 3..6, onClick = {
                vm.confirmStatementAccount(when (choice) { "" -> null; "other" -> other; else -> pick.choices.first { it.key == choice }.last4 })
            }) { Text("Import") }
        },
        dismissButton = { TextButton(onClick = vm::cancelStatementPick) { Text("Cancel") } },
    )
}
