# Spec: on-device AI for messages the app couldn't read (Android + iOS)

Use the phone's built-in language model to read bank/UPI/card messages and statement rows that
the rule-based parsers skipped. Privacy promise unchanged: no network, no INTERNET permission,
nothing leaves the phone, message text never logged.

## Models
- iOS: Apple Foundation Models framework (`SystemLanguageModel.default`), iOS 26+ on Apple
  Intelligence devices, guarded by `#available` and `availability` (app still targets iOS 17).
  Use guided generation (`@Generable` struct) so output is structured.
- Android: ML Kit GenAI Prompt API on Gemini Nano (AICore). Check feature status at runtime;
  unsupported devices simply don't show AI options. HARD REQUIREMENT: the merged manifest must
  still contain no INTERNET / ACCESS_NETWORK_STATE permission (the app manifest removes them with
  tools:node="remove"); verify with `aapt dump permissions`. If the library cannot work without
  INTERNET, or the model download needs the app to have it, stop and report instead of adding it.
- Behind one interface per platform (`MessageReader` with `isAvailable()` and
  `read(text, sender, timestamp) -> Candidate?`), with a fake for tests.

## Output and validation (pure core, unit-tested; the model is never trusted blindly)
Model returns: isTransaction, amount (string as written), direction (DEBIT/CREDIT), merchant,
date (as written, optional), accountLast4 (optional), kind (payment/refund/reversal/failed/
bill payment/cash withdrawal), confidence (0–1).
Accept only if ALL hold:
- isTransaction true; the amount, parsed with the existing Amounts parser, equals an amount that
  appears in the original text (same paise); no amount → reject.
- accountLast4, if given, appears in the text; otherwise drop it.
- merchant, if given, appears in the text (case-insensitive, ≥3 chars) — else drop it.
- date: parsed from the text with the existing date helpers, else the message's own timestamp;
  a date the model gives that isn't in the text is ignored.
- direction must agree with any explicit debit/credit word in the text (debited/credited/spent/
  received/Dr/Cr); if the text has none, accept the model's direction only when confidence ≥ 0.8.
- Messages that look like OTPs, promos, balance-only alerts or statements of dues are never added.
Accepted → a ParsedRecord with the same source/sender/timestamp/raw/rawHash as the skipped message,
so it goes through the normal ingest (duplicates, transfers, tombstones all apply).

## UI
- "Skipped messages" list: "Read with on-device AI" on each, and "Read all with AI" at the top.
  Each result is shown as a preview ("₹450 to Swiggy · debit · HDFC ••1234 · 1 Dec") with Add /
  Not a transaction / Edit. Nothing is added without the user's tap (no auto-add in this version).
- A small "AI" badge on transactions added this way (transaction detail: "Read by on-device AI").
- Settings (Privacy screen): "On-device AI" section — status (available / not supported on this
  phone / model downloading — as reported by the OS), toggle (default on when available), one
  line: "Runs on this phone with Apple Intelligence / Gemini Nano. Nothing is sent anywhere."
- Rate: process sequentially, cancellable, progress "12 of 40".

## Storage
Mark AI-read records so the badge survives: store the rawHashes in a small set (Android: new
table `ai_records(rawHash TEXT PRIMARY KEY, createdAt INTEGER)` with a real migration; iOS: same
table, additive). Backup key `"aiRecords": [{"h","t"}]`. Wipe clears it.

## Tests
Validation with fake model outputs: correct read accepted; invented amount rejected; amount in text
but different from model → rejected; merchant/account not in text dropped; direction conflict
rejected; low-confidence without explicit word rejected; OTP/promo rejected; accepted record dedupes
against an existing SMS of the same payment. Availability-off path hides UI. Migration + backup.
