# Spec: reconciliation (Android + iOS)

Lets the user check, per account and period, that what the app has matches the bank, and fix what
doesn't. Builds on docs/specs/my-accounts.md (account identity, linked cards, not mine). Offline.

## Entry points
- After importing a bank statement (PDF/CSV/Excel), the import summary gets a "Reconcile" button
  that opens the report for that account and the statement's period (first..last row date).
- My accounts → account → "Reconcile…" (pick a period; default: last full month).
- Balances row long-press/menu → "Reconcile".

## The report (one screen, sections hidden when empty)
1. **Balance check** — opening balance + credits − debits = closing balance.
   - From a statement: opening/closing printed on it (or first/last running balance) vs the rows
     the parser read. A difference means rows were skipped or misread: show the difference and the
     skipped rows (raw text) with "Add manually".
   - From the app: for the period, the account's earliest and latest balance observations (SMS
     "Avl Bal" / statement balances) vs the app's transactions on that account (incl. linked
     cards) between them. Difference → "₹X unaccounted between <date> and <date>": walk the
     balance chain and point at the first gap (two consecutive balance observations whose
     difference ≠ the transactions between them), listing the transactions around it.
2. **On the statement, not in the app before this import** — rows that were added as new
   transactions by the import (no SMS/notification/email copy). Informational (missed alerts).
3. **In the app, not on the statement** — the account's transactions in the period with no
   statement record among their sources. Usually a duplicate, a wrong account, a failed/reversed
   payment, or one still pending. Actions per row: Delete (with undo), Move to account…, Mark as
   failed/reversed (excluded), Keep.
4. **Amount or date mismatches** — transactions where a statement record merged with an SMS/
   notification record that has a different amount (shouldn't merge, but via review) or dates more
   than 1 day apart. Action: open the transaction.
5. **Possible duplicates** — open review questions for the account in the period (existing
   review flow).
6. **Result** — "Reconciled ✓ through <date>" when 1–5 are clean (or each remaining item was
   kept explicitly); button "Mark reconciled through <date>". Stored per account; shown on the
   account row and Balances ("✓ reconciled to 30 Nov"). A later change to transactions on or
   before that date clears the mark (with a small note).
- Optional "Accept difference" adds a manual adjustment transaction (category OTHER, note
  "Reconciliation adjustment", excluded from spending by default) so the balance chain closes.

## Rules
- Account scope = the account key, its linked cards, statement records imported for it; NOT_MINE
  accounts can be reconciled too (their data stays excluded from totals).
- Everything computed by a pure core function `Reconcile.report(account, period, txns, records,
  balances, reviews, statementMeta?)` returning sections with transaction ids; unit-tested.
- Statement meta (opening, closing, period, file name, skipped rows) captured at import time and
  kept so the report can be reopened later.

## Storage
- `reconciliations(accountKey TEXT NOT NULL, throughDay INTEGER NOT NULL, closingPaise INTEGER,
  createdAt INTEGER NOT NULL, PRIMARY KEY(accountKey, throughDay))`
- `statement_imports(id INTEGER PRIMARY KEY, accountKey TEXT, fileName TEXT, fromDay INTEGER,
  toDay INTEGER, openingPaise INTEGER, closingPaise INTEGER, rows INTEGER, skipped INTEGER,
  skippedText TEXT, importedAt INTEGER NOT NULL)` (skippedText = JSON array of raw lines, capped).
- Android Room next version with a real migration + schema export + migration test; iOS next
  user_version, additive + test. Backup keys (identical): `"reconciliations": [{"a","d","c","t"}]`,
  `"statementImports": [{"id","a","f","fd","td","o","c","r","s","st","t"}]`. Wipe clears both.

## Tests
Balance check exact/with a skipped row; SMS balance-chain gap located; "not on statement" lists a
duplicate and a wrong-account txn; mismatch detection; reconciled mark cleared by a later edit;
linked card counted; adjustment closes the chain and isn't spending; backup round trip; migration.
Screenshot the report with demo data (one clean account, one with problems).
