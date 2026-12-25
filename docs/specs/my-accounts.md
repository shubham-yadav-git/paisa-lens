# Spec: identify your accounts (Android + iOS)

Users tell the app which accounts, cards and UPI IDs are theirs, what each one is, and what to
call it. Offline only. Same rules and storage keys on both platforms.

## 1. My accounts screen
Reachable from Privacy/settings ("My accounts") and from the Balances screen header.
Lists every account the app has seen, grouped: Bank accounts, Credit cards, Debit cards, Wallets &
meal cards, Not mine. Each row: display name (nickname or "HDFC ••1234"), type, bank, last seen,
number of transactions; tap → account editor.

**Auto-detected accounts** come from data the app already has: distinct `accountLast4` on
transactions/records (with the bank from the sender mapping in Banks), card events (credit cards),
balance observations, meal-card wallets. Key = "acct:<last4>" (same key family as the existing
HIDE_ACCOUNT dismissals). Same last4 at two banks is rare; if it happens, keep one row per last4
and show the most frequent bank (document this).

**Account editor**
- Nickname (free text, max 30 chars), e.g. "Salary account", "Mom's card".
- Type: Savings, Current, Credit card, Debit card, Wallet, Meal card, Loan, Other (auto-guessed:
  card events → Credit card; "debit card"/"card used" SMS → Debit card; Pluxee/Sodexo/meal → Meal
  card; otherwise Savings).
- Bank (picker of known banks + "Other", auto-filled from the sender mapping).
- "This is my account" (default) / "Not mine" (a family member's account whose SMS land on this
  phone): NOT_MINE accounts' transactions are excluded from spending/income/insights/patterns and
  from balances and net worth, but still listed under the account (marked excluded). Changing it
  back restores them. Must not delete anything.
- "Linked to account" (for a debit card: the bank account it draws from). A linked debit card's
  transactions count under the parent account in Balances and account drill-downs; net worth
  counts the parent's balance only once.
- "Add account" button (manual): bank, last4 (3–6 digits), type, nickname. Manual accounts can be
  chosen when importing a statement (see 3).
- Delete only for manual accounts with no transactions; otherwise only edit / mark not mine.

## 2. Your names and UPI IDs (self-transfer detection)
Section "You" on the My accounts screen: the user's own names as banks print them (e.g. "SHUBHAM
YADAV", "S YADAV") and own UPI IDs (e.g. "shubham@okhdfc"). Pre-fill suggestions (not saved until
confirmed) from: counterparty names that appear on both a debit and a credit between two own
accounts within 10 minutes; VPAs in "Paid by"/own-account notifications if available.
Effect: a debit whose counterparty (name similarity ≥ 0.8 via Similarity.merchant, or exact VPA)
matches one of these is treated as a transfer to self: category TRANSFER (unless the user locked
the category), excluded from spending like existing transfers. Same for credits from self.
Apply to existing transactions when an identifier is added/removed (recategorise unlocked ones).

## 3. Statement import picks an account
When importing a PDF/CSV/Excel statement, instead of (or in addition to) asking for the last 4
digits, offer a picker of the user's accounts (non-credit-card, MINE) plus "Other account…"
(enter last 4). If the statement text contains an account number ending (e.g. "XXXXXXXX1234",
"A/c No: …1234"), preselect the matching account.

## 4. Names everywhere
Wherever an account is shown (Balances, card list/detail, transaction detail "Account", drill-down
titles, upcoming card bills, reminders text, transaction rows if they show the account), use the
nickname when set: "Salary account (HDFC ••1234)" in detail screens, just the nickname in tight rows.

## 5. Logic driven by your accounts (required)
Account identity and type change how money is counted, not just labels. Put these rules in the
core (pure, unit-tested) and recompute existing transactions whenever accounts or self IDs change
(never touching user-locked categories, notes, exclusions or deletions).

1. **Transfers between your own accounts are not spending or income.** A debit on one MINE
   account and a credit of the same amount on another MINE account within the existing live
   window (statement rows: same or next day) are linked as a TRANSFER automatically (today the
   matcher only *asks*). If either side is unknown/not mine, keep today's behaviour (ask).
   Also TRANSFER: a debit/credit whose counterparty is one of your names/UPI IDs (section 2), or
   whose narration names one of your other MINE accounts' last4 ("TRANSFER TO XXXX9876").
2. **Credit card bill payments are not spending** (the purchases on the card already were). A
   debit from a MINE bank account that pays a MINE credit card (BILL_PAYMENT kind, card issuer /
   CRED / "credit card" narration, or amount+date matching that card's payment credit event) gets
   the existing category CARD_BILL (isSpending = false) and counts as a payment toward
   that card's statement (existing Paid / Partly paid logic). The card's own "payment received"
   credit is likewise not income.
3. **Wallet / meal card**: a top-up from a MINE bank account to a MINE wallet is a TRANSFER (or the existing WALLET category); spends
   from the wallet count as spending. Meal-card loads (employer benefit) are not counted as income;
   meal-card spends are spending (Food by default).
4. **Loan accounts**: EMI debits to a MINE loan account are spending in the existing category EMI (not
   transfers), and the loan account's "credit" side is not income.
5. **Not mine**: excluded everywhere (spending, income, insights, patterns, budgets, upcoming,
   reminders, balances, net worth, drill-down totals) but still visible under that account.
6. **Linked debit card → bank account**: the matcher treats the card's last4 and the account's
   last4 as the same account (sameAccount), so a debit-card SMS and the account's statement row
   for the same purchase merge; balances/drill-downs roll the card up into the account.
7. **Account type in summaries**: Balances shows only bank/wallet/meal balances (credit cards as
   dues, loans as outstanding if known); "How you paid" groups by account display name; every
   drill-down of an account includes linked cards.
8. **Recompute**: changing an account's type / mine / link, or adding/removing a self ID,
   re-evaluates transfer links, CARD_BILL categories and exclusions for existing data in one
   transaction, with a short toast ("Updated 12 transactions"). Undo for that change is nice-to-have.

All existing totals tests keep passing; add tests for each rule above, including "card bill
payment not double counted" (₹10,000 card spend + ₹10,000 bill payment from bank = ₹10,000 spent).


## 5a. Third-party evidence blocks automatic own-transfer links (fix, Dec 2026)
Bug: own-transfer auto-linking (rule 1) paired ANY same-amount debit/credit on two of your accounts
within the window (statement rows: same/next day), ignoring who the money went to / came from. With a
Google Pay or PhonePe statement ("Received from ANKIT" into SBI, "Paid to NIRAJ" from Kotak, same day,
same amount) these became "transfer between your accounts".
Rule (both platforms, identical):
- A side has THIRD-PARTY evidence if any of its records' counterparty (or the transaction's) is a real
  name/merchant: non-empty after removing generic words (UPI, IMPS, NEFT, RTGS, TRANSFER, TRF, FT, TO,
  FROM, BY, SELF, OWN, A/C, ACCOUNT, digits/masks) and bank names (from the Banks list, e.g. "State
  Bank of India", "HDFC Bank", "Kotak Mahindra Bank"); AND it is not one of your self IDs
  (AccountBook.isSelf); AND it doesn't name one of your accounts ("XX2459", "Self transfer to …").
- A side has OWN evidence if its counterparty/narration names the other account (namedAccount), starts
  with "Self transfer", or isSelf matches.
- Auto-link only if neither side has third-party evidence, or at least one side has own evidence.
  If a side has third-party evidence and no side has own evidence: no link AND no "Transfer between
  your accounts?" question.
- Existing automatic links that fail the new rule are removed on the next recompute (bump the rules
  version so it runs once on upgrade), restoring both sides' categories; links the user confirmed
  (resolved review, shared ref) are kept. "Why this?" no longer says transfer for them.
Tests: GPay-style received-from-A + paid-to-B same day/amount on two accounts → not linked, no
question; plain bank SMS debit/credit with no names (or own name added as self ID) → linked as before;
"Self transfer to Kotak XX2222" + matching credit → linked; upgrade recompute removes a wrong old
auto-link but keeps a user-confirmed one.

## Storage
- Table `accounts(key TEXT PRIMARY KEY, last4 TEXT NOT NULL, bank TEXT, type TEXT, nickname TEXT,
  mine INTEGER NOT NULL DEFAULT 1, linkedTo TEXT, manual INTEGER NOT NULL DEFAULT 0,
  createdAt INTEGER NOT NULL)` — only rows the user edited or added (auto-detected accounts without
  edits are not stored). type ∈ SAVINGS, CURRENT, CREDIT_CARD, DEBIT_CARD, WALLET, MEAL_CARD, LOAN,
  OTHER. linkedTo = another key or null.
- Table `self_ids(value TEXT PRIMARY KEY, kind TEXT NOT NULL, createdAt INTEGER NOT NULL)`,
  kind ∈ NAME, VPA. value stored trimmed; names upper-cased; VPAs lower-cased.
- Android: Room 3 → 4, real Migration(3,4) (CREATE TABLE IF NOT EXISTS), schema 4.json, migration
  test covering 1→…→4 and 3→4 with rows preserved.
- iOS: SQLiteStore user_version 2 → 3, additive; migration test 0→3 and 2→3.
- Backup keys (identical on both): `"accounts": [{"k","l4","b","ty","n","m","ln","man","t"}]`
  (m = 1/0, man = 1/0, nulls allowed) and `"selfIds": [{"v","kind","t"}]`. Missing → empty.
  Wipe clears both.

## Tests
Unit tests: auto-detection (last4 from txns, card events, meal cards; type guesses), nickname shown,
NOT_MINE excluded from summary/insights/patterns/balances/net worth and restored when switched
back, linked debit card counted under parent once, self-name/VPA → TRANSFER (and undone when
removed; locked categories untouched), statement account preselection from "XXXX1234" text,
backup round trip with the new keys, migrations. Existing tests keep passing (Android 134,
iOS 156 today, plus whatever the drill-down merge adds). Screenshot-check the new screens.
