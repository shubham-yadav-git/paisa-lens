# Spec: drill down everywhere (Android + iOS)

Principle: **every number, bar, slice, row or insight that summarises transactions can be tapped
and opens the exact transactions behind it.** The list's total must equal the number tapped
(same inclusion rules: excluded txns, transfers, refunds/offsets, failed, etc. handled exactly as
the summary handled them). Offline, no new permissions.

## One filter, one screen
- A pure `TxnFilter` (core, unit-tested) with optional fields:
  `from`/`to` (epoch ms, inclusive/exclusive), `direction`, `kinds` (set), `category`,
  `merchantKey` (Similarity key, same as recurring/patterns use), `accountLast4`,
  `weekday` (1..7, ISO Mon=1), `hourFrom`/`hourTo` (local hour range, may wrap past midnight,
  e.g. 22..4), `ids` (explicit set, for anything easier to express as ids), `title`, `subtitle`.
  `apply(views)` returns matching TxnViews newest first.
- **The summary code produces the filter** (or the exact ids) for each element it emits, so
  the inclusion rules live in one place. Where a summary already computes ids/lists, pass ids.
- A generic **Drill-down screen**: title + subtitle (e.g. "Food & dining · December 2026"),
  header with total (net, using the same sign rules as the tapped number) and count, optional
  small breakdown chips (by merchant or by category, top 5, tappable → narrower drill-down),
  then the day-grouped transaction list reused from Transactions (same row, tapping opens the
  existing transaction detail; delete/undo works there too). Empty state if nothing matches.
- Back navigation returns to where the user was (scroll position kept where the platform makes
  it cheap).

## What must be drillable (find every one in the UI; this list is the minimum)
Home / Overview:
- "Spent in <month>" hero → that month's spending txns. Income tile, Refunds tile → theirs.
- Budget progress → the month's spending counted against the overall budget.
- 6-month trend bars → that month's spending.
- "Where it went" category rows/slices → category + month.
- "What stands out" insights: top merchant → merchant + month; late-night → hour range + month;
  any other insight → its own filter/ids (every insight type must carry one).
- Balances rows → that account's transactions (accountLast4), all time, newest first.
- Upcoming rows → that merchant's past payments (merchantKey) or card's transactions.
- Credit card rows/detail: "Spent since the statement" → those txns.
Insights:
- Weekday bars, hour bars → month + weekday / hour.
- Category budgets rows → category + month.
- Recurring rows → merchantKey history.
- Patterns overview: every stat/row/chart element (top merchants, top categories, busiest
  day/time, monthly averages, fixed commitments, biggest spends, any trend bar, etc.) →
  its filter over the overview's period.
Transactions: search results already list txns (no change). Card detail list exists (no change).

## Tests
- TxnFilter unit tests (each field, hour wrap, weekday, combined).
- For each summary type: the drill-down list's total equals the summary number for the demo /
  fixture data (Home hero, income, refunds, a category, a trend month, top merchant, late-night,
  weekday, hour, a patterns row, account balance list non-empty, upcoming merchant history).
- Existing tests keep passing. Screenshot-check a few drill-downs with demo data.
