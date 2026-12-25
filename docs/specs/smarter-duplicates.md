# Spec: smarter duplicate detection (Android + iOS)

Goal: fewer double-counted payments AND fewer "possible duplicate" questions, without ever merging
two real payments. Rules first (exact, explainable); on-device AI only as an extra opinion on the
pairs the rules can't decide. Both platforms implement the same logic and the same shared test
vectors (`testdata/duplicates.json`, consumed by both test suites like testdata/pdf-statements.json).

## 1. Balance evidence (strongest signal, deterministic)
Bank SMS and statements carry the balance after the payment ("Avl Bal", running balance).
For a candidate pair on the same account (incl. linked card) with balances on both sides:
- Both records report the SAME balance after a same-amount, same-direction movement → the same
  payment → merge (even without ref/name; overrides name mismatch).
- Balances differ by exactly the amount (b2 = b1 − amount for debits, + for credits) → two
  consecutive payments → never merge; do not ask.
- Otherwise balances are inconclusive (other payments in between) → fall through.
Also use the account's balance chain: if the balances immediately before and after the time window
are known and (before − after) equals the amount once, the copies are one payment; if it equals
twice the amount, they are two. Unit-test both.

## 2. Merchant identity (aliases)
- Built-in alias table (core, data file shared by both apps: `testdata/merchant-aliases.json`,
  bundled as an asset/resource): brand ↔ legal names ↔ known UPI handles. Seed it with common
  Indian merchants: Swiggy (Bundl Technologies), Zomato (Zomato Ltd / Eternal), Blinkit (Grofers /
  Blink Commerce), Zepto (Kiranakart), Ola (ANI Technologies), Uber (Uber India Systems), Rapido
  (Roppen Transportation), Flipkart (Flipkart Internet), Myntra (Myntra Designs), Amazon (Amazon Pay /
  Amazon Seller Services), BigBasket (Supermarket Grocery Supplies / Innovative Retail Concepts),
  Nykaa (FSN E-Commerce), Dunzo, PhonePe, Paytm (One97 Communications), Airtel (Bharti Airtel / Bharti
  Hexacom), Jio (Reliance Jio Infocomm), BookMyShow (Bigtree Entertainment), MakeMyTrip, IRCTC,
  Netflix, Spotify, YouTube/Google Play (Google India Digital), Apple (Apple Services), Tata 1mg,
  PharmEasy, Cult.fit (Curefit), Urban Company (UrbanClap), BESCOM/electricity boards. Only names
  that are public company/brand facts.
- Payment gateways/aggregators are NOT merchant names: BillDesk, Razorpay, PayU, Cashfree, CCAvenue,
  Paytm Payments Gateway, Juspay, "PG", "Payment Gateway". A gateway name on one side and any
  merchant on the other is neutral (neither match nor mismatch).
- Learned aliases: when the user answers "Same payment?" = yes for two different merchant keys, store
  the pair (table `merchant_aliases(a TEXT, b TEXT, createdAt INTEGER, PRIMARY KEY(a,b))`, both
  platforms, backup key `"merchantAliases": [{"a","b","t"}]`, wipe clears). Answer "no" → store as a
  known-different pair (same table with a flag column `same INTEGER`), so it isn't asked again for
  that merchant pair at the same amount on the same day.
- Similarity uses: alias table/learned aliases → exact; then the existing key/similarity.

## 3. Other deterministic signals
- Time of day: copies with exact times more than 30 min apart (both time-known, live sources) → no
  merge, unless a shared ref.
- Ref families: UPI RRN (12 digits) vs PhonePe transaction ID (T + digits) vs card auth code are
  different kinds of ids; a mismatch between DIFFERENT kinds is neutral, between the same kind is
  "different payments".
- Count check: if a statement has N rows of ₹X to M on a day and the app already has K live copies,
  merge min(N, K) one-to-one (closest time first) and add the rest; never collapse N rows into one.

## 4. On-device AI as a second opinion (only for pairs still in "ask")
- Uses the same platform model as docs/specs/on-device-ai.md (Apple Foundation Models / Gemini Nano
  via ML Kit Prompt API), only when available and the AI toggle is on.
- Input: the two raw texts (or statement row text) plus amounts/times. Output (guided):
  samePayment (yes/no/unsure), sameMerchant (yes/no/unsure), confidence 0–1, reason (≤ 80 chars,
  from a fixed list: same merchant name / merchant legal name / same reference / different merchant /
  different time / gateway only / unsure).
- The AI NEVER merges or splits on its own. It only:
  - orders the review list (likely-same first) and shows a hint on the question card:
    "On-device AI: probably the same payment (merchant legal name)".
  - if the user then confirms, the learned alias (section 2) is stored, so the rules handle it next
    time without the AI.
- Validation: the AI's merchant claim is ignored if neither name appears in its alias reasoning
  (i.e. only the fixed reason list is shown), amounts/dates always come from the records.
- Runs in the background after an import, one pair at a time, cancellable; results cached per pair
  (in memory/kv; not backed up). No text logged.

## 5. "Find duplicates" scan (manual, both platforms)
- Privacy/Settings → "Check for duplicates" (and in reconciliation's Possible duplicates section):
  re-runs sections 1–3 across existing transactions (same account, ±1 day, same amount) and creates
  review questions for new suspects; shows "N possible duplicates found". Never auto-merges existing
  transactions except balance-proven ones (section 1, same balance), which are merged with Undo.

## Tests (shared vectors in testdata/duplicates.json, each case: records → expected txn count +
expected review count)
same balance merges without ref; consecutive balances never merge; balance chain one vs two;
Swiggy ↔ BUNDL TECHNOLOGIES merges; Razorpay gateway neutral; learned alias after "yes"; known-
different after "no" not re-asked; times 2 h apart not merged; RRN vs PhonePe T-id neutral; two RRNs
differ → separate; statement 3 rows vs 2 SMS → 3 txns; AI hint ordering with fake model; AI never
merges; scan finds a planted duplicate; migration + backup for merchant_aliases.

---

# Shared formats and decisions (written with the iOS implementation; Android follows these)

## testdata/merchant-aliases.json
Bundled unchanged by both apps (iOS references the repo file in the Xcode project).
- `noise`: words dropped from every name before anything else (company suffixes, "india", "www", "com").
- Words: lower-case the name, split on everything that is not a letter or digit, drop `noise`.
  For a name containing "@" only the part before it (the handle) is used.
- `brands[]`: `names` match only when **all** the words equal them; `prefixes` (legal names,
  distinctive brands) match the **leading** words, longest first ("bundl technologies private lim"
  → Swiggy, "motorola" → nothing). `upi`: handle stems; the handle is the stem, or the stem followed
  by digits only, or by ".", "_" or "-" and anything.
- `gateways.names`: phrases removed from the name. If only `gateways.filler` words (or nothing)
  remain, the name is *gateway only*: similarity 0 against everything, itself included, and never
  learned. Otherwise the rest is read as the merchant ("PAYU*SWIGGY" → Swiggy).
- Similarity(a, b): gateway only → 0; same brand → 1; learned pair → 1; else the existing
  `Similarity.merchant` on the names (gateway words removed). `Similarity.key` is unchanged.
- **Merchant key** (learned pairs): the words joined, then only a–z kept. "SS Retail" → "ssretail".

## Learned pairs: table and backup
`merchant_aliases(a TEXT, b TEXT, createdAt INTEGER, same INTEGER NOT NULL DEFAULT 1,
amountPaise INTEGER NOT NULL DEFAULT 0, day INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(a,b))`, `a < b`.
`amountPaise` / `day` (local epoch day of the later transaction) are used when `same = 0`.
Backup: `"merchantAliases": [{"a","b","t","s":1|0,"p":amountPaise,"d":day}]`; `s` absent = 1.
Not stored: equal or short (< 3 letters) keys, a gateway on either side, two names of one built-in
brand, transfer questions, and (for `same = 1`) a name with 4 or more digits in a row (QR codes,
terminals: the key drops the digits and would stand for every such shop). A later answer for the same keys replaces the row. A `same = 0` row
stops merging and asking for that key pair when the amount matches and either record is on that day;
a shared reference or the same balance still wins.

## Matching order and exact rules
1. Raw duplicates, FAILED, shared reference (unchanged).
2. Hard vetoes (never merged, never asked): other amount or direction; same feed; conflicting
   references; accounts differ (linked cards are one); two SMS / notification records with known
   times more than 30 min apart; statement involved and days more than 1 apart; order more than
   36 h apart; otherwise more than 30 min apart.
3. References: RRN = 9–12 digits (leading zeros already dropped), PhonePe = `T` + 15 or more
   digits, card auth = 6 letters/digits with a digit. Two different refs conflict if they are the
   same kind **or either is of no known kind**; two different known kinds are neutral.
4. Balance, only when both accounts are known and the same: equal → merge (score 100); differ by
   exactly the amount → never. Equal balances prove nothing if the same amount went back the other
   way between the two records. Same feed stays a veto (two SMS are never merged by balance).
5. Balance chain, only when 4 says nothing: the latest timed balance before and the earliest after
   the pair on that account (whole days when a statement row is involved), net of every other known
   movement between them (any movement without an account → no conclusion). Once → one payment,
   twice → two. No conclusion either when a day-only transaction falls on the day of the before or
   after balance, or a movement in between has an open "Same payment?" question (it may be counted
   twice). The "after" balance often arrives later, so the scan evaluates it again.
6. Fuzzy score as before, with the similarity above.
7. Count check: several candidates with the same proof or the same auto-merge score, a statement on
   one side and only live copies on the other (either order), one account and matching names → the
   closest in time is taken. Not used against deleted-payment ghosts. Other ties still ask.

## Scan, answers, Undo
The scan compares every record of two transactions of one amount and direction (any veto ends it),
skips pairs that ever had a question and transfer / refund pairs, uses each transaction once, and
skips reconciliation adjustments, and
merges only *equal balance* pairs with a single partner (not when both sides carry user edits);
a chain or a shared ref only asks. "Separate" (unmerge) and Undo record an answered question so the
pair is left alone. A merge keeps the note, chosen category, exclusion and links of either side, and
closes open questions that can no longer be true.

## On-device AI
Open non-transfer questions only, one at a time; cached in memory by the two transactions' record
hashes. `confidence < 0.5` reads as unsure. A reason is shown only if the records support it: the
merchant reasons need both names and must agree with the verdict, "same reference" needs equal refs,
"different time" different times, "gateway only" a gateway name. Order: yes (by confidence), no
opinion, no.

## testdata/duplicates.json
Written by `testdata/tools/make_duplicates.py`. `zone`, then `cases[]`:
- `records[]`: ParsedRecord fields; `rawHash` = SHA-256 of `source|sender|timestamp|raw`. Ingest
  **one at a time in listed order** (not the batch import, which re-sorts).
- `links[]` `{after, card, account}`: after record index `after`, mark `card` as a debit card linked
  to `account`. `answers[]` `{after, accept}`: after that record, answer the newest open question.
- `scan: true`: run "Check for duplicates" once after all records.
- `ai[]` `{a, b, opinion}`: the fake model's answer for the raw texts of records `a` and `b`.
- `expected`: `txns`, `reviews` (open questions), and where present `found`, `merged`,
  `reviewOrder` (each question as the record indexes of its two transactions, in shown order),
  `hints` (card line per question in that order, null for none).
