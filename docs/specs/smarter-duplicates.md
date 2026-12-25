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
