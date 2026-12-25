# Spec: "Explain this transaction" + per-transaction duplicate check (Android + iOS)

On every transaction's detail screen, the user can see in plain words WHY the app shows it the way
it does, and check that one transaction for duplicates. Offline; no new permissions.

## 1. "Why this?" section (deterministic, always available)
A section on transaction detail (collapsed by default, "Why this?" header; expand state remembered),
built by a pure core function `Explain.transaction(txnId, repo state) -> [ExplainLine]` from the same
rules the app uses (no separate logic that could drift). Each line has a kind/icon, text, and an
optional action. Lines, only those that apply:
- **Where it came from**: one line per source record: "Bank SMS from HDFCBK · 24 Dec, 9:15 pm",
  "PhonePe notification", "HDFC statement (dec.pdf), row 14", "Order email from Amazon",
  "Read by on-device AI", "Added by you". Tap → shows the raw text (existing raw view).
- **Why these were combined** (≥ 2 sources): the matcher's actual reason for each merge, from a
  stored/recomputed decision: "Same UPI reference 436512340007", "Same balance after payment
  (₹9,550)", "Same day, amount and merchant (Swiggy = Bundl Technologies)", "You confirmed same
  payment". Record the reason at merge time (`merge_reasons` or a field on the record link; both
  platforms identical; backup key `"mergeReasons"`); for older merges recompute best-effort and say
  "Combined earlier (same amount, day and account)".
- **How it's counted**: exactly one of: "Counted as spending in <Category>" / "Counted as income" /
  "Refund: reduces spending" / "Not counted: transfer between your accounts (HDFC ••1234 → SBI
  ••9876)" / "Not counted: credit card bill payment for Axis ••5566" / "Not counted: wallet top-up"
  / "Not counted: account marked not mine (Mom's account)" / "Not counted: you excluded it" /
  "Not counted: failed or reversed". Uses the same predicate as summaries (`counts`), with the reason
  from AccountRules / categorizer.
- **Category**: "Food & dining, from merchant Swiggy" / "…because you set it" / "…because you set
  all Swiggy payments to Food" / "Food (meal card spend)". Action: Change category.
- **Account**: nickname + bank ••last4, "linked debit card of Salary account" when relevant.
  Action: Open account.
- **Links**: "Refund of ₹499 Myntra on 12 Dec" / "Linked transfer: credit on SBI ••9876" / "Paid
  toward Axis card statement of 30 Nov". Action: open the linked transaction.
- **Recurring**: "Part of a monthly pattern: Netflix about ₹649, 6 times". Action: drill-down.
- **Reconciled**: "Reconciled with HDFC statement through 30 Nov".
- **Open questions**: "Possible duplicate of ₹450 Swiggy at 9:20 pm" with the review actions inline.

## 2. "Check for duplicates" for this transaction
A button in the section: runs the same duplicate logic (smarter-duplicates: balance evidence,
aliases, ref families, time veto, learned answers) against this transaction only (same account incl.
linked cards, ±1 day, same amount, plus ±3 days for statement rows). Result sheet:
- "No duplicates found" with the reasons the closest candidate was ruled out, e.g. "₹450 Swiggy on
  23 Dec: different day and the balance shows two payments".
- Or a list of suspects, each with the evidence for and against and actions: "Same payment —
  combine" (records a learned answer, Undo) / "Different payments" (records answer). Balance-proven
  duplicates are labelled "Proven by balance".
- If on-device AI is available and on, each undecided suspect also gets the AI hint line from
  smarter-duplicates §4 (hint only).

## 3. Optional plain-language summary (on-device AI)
If on-device AI is available and on: a "Summarise" button above the lines produces 1–2 sentences
from the ExplainLines ONLY (the model gets the line texts, not raw messages). Shown with "On-device
AI" label; if it fails, nothing is shown. Never stored. Validation: the summary must not contain any
amount that isn't in the lines (else discard).

## Tests (both platforms; shared vectors in testdata/explain.json: records + answers → expected line
kinds and key texts)
single SMS; merged SMS + statement by ref; merged by balance; merged by alias; user-confirmed merge;
transfer between own accounts; card bill payment; not mine; excluded; refund link; recurring; locked
category; reconciled; open duplicate question; per-txn check finds a planted duplicate; per-txn check
rules out a consecutive payment by balance with the reason; AI summary with an invented amount is
discarded (fake model). Migration + backup for merge reasons.

## Shared files (written by the iOS implementation; Android reuses them unchanged)

### Stored merge reasons
Table `merge_reasons` (`user_version` 7): `rawHash TEXT PRIMARY KEY NOT NULL, withHash TEXT, code TEXT NOT NULL,
createdAt INTEGER NOT NULL`. One row per record that joined others (the first record of a transaction has none);
`withHash` is the record that showed it was the same payment. Backup key `"mergeReasons"`:
`[{"h": rawHash, "w": withHash or null, "c": code, "t": createdAt}]`; absent → empty; unknown codes are skipped.
`code`, strongest first: `ref`, `balance` (same printed balance), `balance_chain` (the account balance moved
once), `merchant` (name similarity ≥ 0.8, aliases included), `similar` (≥ 0.5), `time` (nothing else),
`confirmed` (the user). Separating a record drops its reason; deleting drops the rows (Undo restores them).

### Line kinds
`source`, `merge_reason`, `counted`, `category`, `account`, `link`, `recurring`, `reconciled`, `question`, in this
order. Dates are in the data's time zone, `d MMM` (plus the year when it isn't the current one), times `h:mm a`
with lower-case am/pm.

### testdata/explain.json (generator: testdata/tools/make_explain.py)
`{version, zone, now, cases: [...]}`; `now` is the clock for date texts. A case, applied in this order on an empty store:
- `accounts`: `[{last4, type?, nickname?, mine?, linkedTo?}]`
- `cardEvents`: `[{cardLast4, issuer, type, amountPaise, timestamp, dueDay?}]`
- `records`: the duplicates.json record shape, ingested one by one (rawHash = hash of source, sender, timestamp,
  `raw`). `"ai": true`: added as an on-device AI reading.
- `actions`: `answer {accept}` (the open question), `exclude {record}`, `category {record, category, all}`,
  `link {card, account}` (a debit card linked afterwards), `reconcile {account, throughDay, statement}` (an imported
  statement of that file name plus the mark), `forgetReasons` (data from before reasons were recorded).
- `subject`: index of a record; the case is about the transaction holding it.
- `lines` (optional): the exact kind sequence; each `{kind, contains: [substrings]}`.
- `check` (optional): `{suspects: [{record, proven, for: [substrings], against: [substrings]}], ruledOut:
  [{record, contains: [substrings]}]}`, in order. An empty `against` means there is none. The check changes nothing.
- `summary` (optional): `{model, shown}`: what a fake model returns for this case's line texts, and whether it is shown.

### Summary validation
Money amounts in the summary (`₹450`, `Rs. 450`, `450 rupees`) must be money amounts in the lines; every other
number must be a number in the lines; `hundred`, `thousand`, `lakh`, `crore`, `million` only if a line says it.
