# Spec: dismiss and delete (Android + iOS)

Users can remove things that are wrong or unwanted. Same rules on both apps. Offline only.

## 1. Delete a transaction
- Where: transaction detail screen ("Delete" button, destructive style) and a swipe /
  long-press action in the transactions list.
- Confirm dialog: "Delete this transaction? It won't come back if the same SMS or statement
  is read again." Buttons: Delete / Cancel. After deleting, show an "Undo" snackbar/toast
  for ~5 s that fully restores it (same id or equivalent, same records, same category/note).
- Deleting removes the transaction and all its source records (SMS/notification/statement
  rows). Linked rows: clear `transferPeerId` on the peer, clear `offsetOfId` references to it,
  remove pending review items that mention it.
- **Tombstones:** store every deleted record's `rawHash` in a new table
  `deleted_hashes(rawHash TEXT PRIMARY KEY, deletedAt INTEGER)`. Ingestion (live SMS,
  past-SMS backfill, notification, email, statement/CSV/PDF/Excel import, paste, Shortcuts,
  Takeout mbox) must skip any record whose rawHash is tombstoned. Undo removes the tombstones.
- Multi-select delete in the transactions list: long-press to enter selection, "Delete N"
  with the same confirm + undo. (If this is a lot of UI work on a platform, single delete is
  the must-have; multi-select is nice-to-have — say which you did.)

## 2. Dismiss in Upcoming
Each upcoming item gets two actions (swipe actions / context menu / long-press menu):
- **"Skip this time"**: hides only this occurrence (key = item key + expected epoch day).
- **"Not a regular bill"**: hides this merchant from Upcoming and from bill reminders for
  good (key = recurring merchant key as used by recurring detection, e.g. Similarity key;
  for card bills: "card:<last4>").
- A small "Hidden items (N)" row at the bottom of Upcoming opens a list where each can be
  restored ("Show again").
- Dismissed items are also excluded from reminder scheduling.

## 3. Hide accounts and cards
- Balances list: per account "Hide this account" (key = "acct:<last4>"); hidden accounts are
  excluded from the list and from net worth. "Hidden accounts (N)" row to restore.
- Credit cards list / card detail: "Hide this card" (key = "card:<last4>"); hides it from the
  Credit cards section, its dues from net worth and Upcoming, and its reminders.
  Restorable the same way. Hiding is not deleting: data stays.

## Storage
- New table `dismissals(key TEXT PRIMARY KEY, kind TEXT NOT NULL, untilEpochDay INTEGER,
  createdAt INTEGER NOT NULL)` where kind ∈ SKIP (one occurrence; key includes the day),
  NOT_BILL, HIDE_ACCOUNT, HIDE_CARD. `untilEpochDay` null = forever; for SKIP set it to the
  occurrence day + 7 and ignore/prune expired rows.
- Android: Room version 2 → 3 with a real Migration(2,3) (CREATE TABLE IF NOT EXISTS for both
  tables); extend the existing SQL migration test to cover 1→2→3 and 2→3; export schema 3.json.
- iOS: SQLiteStore user_version 1 → 2, additive (CREATE TABLE IF NOT EXISTS for both);
  extend the migration test (0→2 and 1→2).
- Backup (both, identical keys): `"dismissals": [{"k","kind","u","t"}]` (u = untilEpochDay or
  null, t = createdAt) and `"deletedHashes": [{"h","t"}]`. Missing keys restore as empty.
  Wipe clears both tables.

## Tests
Unit tests: delete removes txn + records and tombstones hashes; re-ingesting the same SMS /
statement row after delete does nothing; undo restores and re-ingest then dedupes normally;
transfer/offset links cleaned; Upcoming filtering for SKIP (only that occurrence, expires),
NOT_BILL (merchant gone, reminders gone), HIDE_CARD (card gone from cards, net worth,
upcoming, reminders), HIDE_ACCOUNT (gone from balances + net worth); backup round trip with
the new keys. Keep all existing tests passing. Screenshot-check the new UI with demo data.
