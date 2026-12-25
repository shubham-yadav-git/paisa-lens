# Spec: balances, credit-card tracker, upcoming bills (Android + iOS)

Both apps build the same three features with the same rules. Everything stays on the
device: no network, no new permissions beyond notifications (already declared on Android).
Shared test data: `testdata/card-sms.json` (card statements and limits).

## 1. Account balances
Source: stored records that carry a balance (`RecordEntity.balancePaise` on Android, the
same field on iOS), grouped by `accountLast4` (null last4 → skip).

- **Balance of an account** = balance from the newest record (by timestamp) for that last4
  whose balance is non-null, with that record's timestamp as "as of".
- Bank name: derived from the sender ID (HDFCBK→HDFC, SBIUPI/SBIINB/CBSSBI→SBI, ICICIB/ICICIT→ICICI,
  AXISBK→Axis, KOTAKB→Kotak, PNBSMS→PNB, BOBTXN→Bank of Baroda, CANBNK→Canara, UNIONB→Union,
  INDUSB→IndusInd, YESBNK→Yes, FEDBNK→Federal, AUBANK→AU, IDBIBK→IDBI, BOIIND→Bank of India,
  IDFCFB→IDFC FIRST, PAYTMB→Paytm Payments Bank, PLUXEE/SODEXO→Pluxee, ZETA→Zeta; strip the
  "XX-" prefix and "-S/-T/-P" suffix; unknown → the cleaned sender). Pure function, unit-tested.
- Meal-card wallets (Pluxee/Sodexo/Zeta) are listed separately as "Meal card".
- Hide balances older than 60 days (stale); show "as of 3 days ago" style age otherwise.
- **Net worth line** = sum of shown bank balances − sum of credit-card outstanding (section 2).
  Label it "Bank balances minus card dues (from your SMS)". If no balances, hide the line.
- UI: a "Balances" card on Home (top accounts, total) → a full list screen.

## 2. Credit-card tracker
New pure parser `CardAlerts.parse(sender, body, timestamp) -> CardEvent?` run on every SMS
alongside SmsParser (it does NOT replace it; statements stay ignored by SmsParser).
Events:
- `STATEMENT(card last4, issuer, totalDuePaise, minDuePaise, dueDate: LocalDate?)`
  Triggers: "statement" or "is due"/"due by"/"due date" with a credit-card mention. Amounts
  after "total (amount|amt) (due|of)" / "Rs X is due" and "min(imum)? (amount|amt)? due".
  Due date formats: 30-AUG-26, 05/01/2027 (DD/MM), 12 Jan 2027, 08-01-2027, 15-Jan-27.
  Two-digit years are 20YY. Total 0 → dueDate may be null.
- `LIMIT(card, issuer, availableLimitPaise)` from "Avl Lmt"/"Avl Limit"/"available limit
  is" on credit-card messages (not debit cards, not bank accounts).
- `CREDIT_LIMIT(card, issuer, creditLimitPaise)` from "limit has been increased to".
- Issuer from the sender ID (same mapping as section 1; SBICRD→"SBI Card", AMEXIN→"Amex",
  HSBCIN→"HSBC", ONECRD→"OneCard", RBLCRD→"RBL").
- Must pass every case in `testdata/card-sms.json` (corpus test on both platforms, same
  harness style as the existing SMS corpus tests).
- Storage: new table `card_events(id, cardLast4, issuer, type, amountPaise, minDuePaise?,
  dueDate (epoch day)?, timestamp, rawHash UNIQUE)`. Android: Room version 1 → 2 with a real
  `Migration(1,2)` (CREATE TABLE + unique index) — existing users must keep their data;
  add a migration test if feasible. Include in encrypted backup/restore. Wipe clears it.
- Also backfill: when the user runs the existing "read past SMS" import, card events are
  extracted too.
- **Per-card view** (cards are identified by last4; issuer for display):
  - Latest statement: total due, min due, due date, days left; "Paid" if a BILL_PAYMENT
    credit for that card last4 (or a bill payment debit whose counterparty mentions the
    card issuer/CRED) with amount ≥ total due exists after the statement timestamp;
    "Partly paid ₹X" if smaller.
  - Spend this cycle = sum of PAYMENT debits on that card last4 since the latest statement
    timestamp (or last 30 days if no statement).
  - Utilisation = (creditLimit − availableLimit)/creditLimit when both known; otherwise hide.
- UI: "Credit cards" section (Home card → list → card detail).
- **Reminder**: 3 days and 1 day before a due date if not Paid, at ~10:00 local. Android:
  WorkManager daily periodic work (no network constraint) or AlarmManager — pick the
  simplest reliable option; respect a Settings toggle "Bill reminders" (default on).
  iOS: schedule UNCalendarNotificationTrigger local notifications whenever card events or
  recurring data change; ask notification permission the first time a reminder would be
  scheduled, with a one-line explanation.

## 3. Upcoming bills & subscriptions
Pure function over existing recurring detection (Android `Insights.recurring`, iOS same):
- For each recurring item: next expected date = last + interval (already computed as
  `nextExpected`); include items due within the next 35 days or overdue by ≤ 7 days.
- **Price change**: if the latest amount differs from the previous occurrence by ≥ 5% and
  ≥ ₹10, flag "Price went up/down ₹A → ₹B".
- **Maybe unused**: monthly subscription in a streaming/software/app category with ≥ 3
  occurrences — no flag needed beyond listing; skip this (out of scope).
- Merge in credit-card due dates from section 2 as bill items.
- UI: an "Upcoming" list (next 35 days, grouped This week / Later this month / Next month)
  reachable from Home ("3 bills due this week · ₹2,348").
- Reminder: the day before a recurring payment ≥ ₹100 is expected (same toggle).

## Testing
- Unit tests for: bank-name mapping, balances (newest-wins, stale hiding, net worth),
  CardAlerts corpus, card status (paid / partly paid / due), cycle spend, utilisation,
  upcoming list (window, grouping, price change).
- Keep all existing tests passing. UI checked by screenshots with demo data (extend the
  DEBUG demo data so each feature shows something: 3 bank balances, 2 cards with a statement
  each — one paid, one due in 2 days — and a few recurring bills incl. one price increase).
