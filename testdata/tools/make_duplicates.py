"""Writes testdata/duplicates.json (docs/specs/smarter-duplicates.md). Run from anywhere:
python3 testdata/tools/make_duplicates.py. Expected counts are written by hand from the spec."""
import json, os
from datetime import datetime, timedelta, timezone

IST = timezone(timedelta(hours=5, minutes=30))
BASE = datetime(2026, 12, 10, 10, 0, tzinfo=IST)
SENDERS = {"SMS": "AD-HDFCBK", "NOTIFICATION": "PhonePe", "STATEMENT": "hdfc.pdf"}


def rec(source, minutes, who, amount=500_00, acct="1234", ref=None, bal=None, direction="DEBIT", kind="PAYMENT", sender=None, tag=""):
    at = BASE + timedelta(minutes=minutes)
    timed = source != "STATEMENT"
    if not timed:
        at = at.replace(hour=12, minute=0)
    ts = int(at.timestamp() * 1000)
    raw = f"{source} {who} {amount} {direction} {at:%d/%m/%y}" + (f" {at:%H:%M}" if timed else "") + (f" {tag}" if tag else "")
    return {"source": source, "sender": sender or SENDERS[source], "timestamp": ts, "amountPaise": amount, "direction": direction,
            "kind": kind, "channel": "UPI", "ref": ref, "accountLast4": acct, "counterparty": who, "balancePaise": bal,
            "raw": raw, "timeKnown": timed}


def sms(minutes, who, **kw):
    return rec("SMS", minutes, who, **kw)


def note(minutes, who, **kw):
    return rec("NOTIFICATION", minutes, who, **kw)


def row(minutes, who, **kw):
    return rec("STATEMENT", minutes, who, **kw)


cases = []


def case(name, records, txns, reviews, **extra):
    c = {"name": name, "records": records}
    expected = {"txns": txns, "reviews": reviews}
    for k in ("found", "merged", "reviewOrder", "hints"):
        if k in extra:
            expected[k] = extra.pop(k)
    c.update(extra)
    c["expected"] = expected
    cases.append(c)


DAY = 24 * 60

# 1. balance evidence
case("same balance merges without ref or name", [sms(0, "SHARMA STORES", bal=9000_00), row(0, "SS RETAIL", bal=9000_00)], 1, 0)
case("same balance merges outside the live window", [sms(0, "SHARMA STORES", bal=9000_00), note(20, "SS RETAIL", bal=9000_00)], 1, 0)
case("consecutive balances never merge", [sms(0, "SWIGGY", bal=9000_00), row(0, "SWIGGY", bal=8500_00)], 2, 0)
case("debit, reversal, same debit again stays three",
     [sms(0, "SWIGGY", bal=9000_00), sms(3, "SWIGGY", bal=9500_00, direction="CREDIT", kind="REVERSAL"),
      sms(6, "SWIGGY", bal=9000_00, tag="again")], 3, 0)
case("balance chain moved once: one payment",
     [sms(-60, "BESCOM", amount=100_00, bal=10000_00), sms(0, "SHARMA STORES"),
      sms(60, "JIO", amount=200_00, bal=9300_00), note(20, "SS RETAIL")], 3, 0)
case("balance chain moved twice: two payments",
     [sms(-60, "BESCOM", amount=100_00, bal=10000_00), sms(0, "SHARMA STORES"),
      sms(60, "JIO", amount=200_00, bal=8800_00), note(2, "SS RETAIL")], 4, 0)

case("a day-only movement on an end day leaves the chain silent",
     [sms(-60, "BESCOM", amount=100_00, bal=10000_00), sms(0, "SHARMA STORES"),
      sms(60, "JIO", amount=200_00, bal=9300_00), row(60, "CASH BACK", amount=40_00, direction="CREDIT"),
      note(20, "SS RETAIL")], 5, 0)

# 2. merchant identity
case("Swiggy and its legal name merge", [sms(0, "SWIGGY"), row(0, "BUNDL TECHNOLOGIES")], 1, 0)
case("a UPI handle and a legal name merge", [sms(0, "swiggy8@ybl"), row(0, "BUNDL TECHNOLOGIES PRIVATE LIMITED")], 1, 0)
case("a gateway is neutral against a merchant", [sms(0, "SWIGGY"), row(0, "RAZORPAY")], 2, 1)
case("the same gateway on both sides is no name evidence", [sms(0, "RAZORPAY"), row(0, "RAZORPAY SOFTWARE PRIVATE LIMITED")], 2, 1)
case("learned alias after yes",
     [sms(0, "SHARMA STORES"), row(0, "SS RETAIL VENTURES"), sms(DAY, "SHARMA STORES"), row(DAY, "SS RETAIL VENTURES")],
     2, 0, answers=[{"after": 1, "accept": True}])
qr = [sms(0, "SHARMA STORES"), row(0, "paytmqr281005@paytm"),
      sms(DAY, "SHARMA STORES"), row(DAY, "paytmqr999999@paytm")]
case("a yes about one numbered QR code is not learned for the others", qr, 3, 1, answers=[{"after": 1, "accept": True}])
different = [sms(0, "SHARMA STORES"), note(1, "SS RETAIL", acct=None),
             sms(240, "SHARMA STORES", tag="2"), note(241, "SS RETAIL", acct=None, tag="2")]
case("known different after no is not asked again that day", different, 4, 0, answers=[{"after": 1, "accept": False}])
case("known different is asked again another day",
     different + [sms(DAY, "SHARMA STORES", tag="3"), note(DAY + 1, "SS RETAIL", acct=None, tag="3")],
     6, 1, answers=[{"after": 1, "accept": False}])

# 3. other signals
case("exact times two hours apart are not merged", [sms(0, "SWIGGY"), note(120, "SWIGGY")], 2, 0)
case("a late live copy of a payment with a statement row stays separate",
     [sms(0, "SWIGGY"), row(0, "SWIGGY"), note(120, "SWIGGY")], 2, 0)
case("RRN against a PhonePe transaction id is neutral",
     [sms(0, "SWIGGY", ref="436512345000"), row(0, "SWIGGY", ref="T2612012115123456789")], 1, 0)
case("two different RRNs stay separate",
     [sms(0, "SWIGGY", ref="436512345000"), row(0, "SWIGGY", ref="436598765432")], 2, 0)
chai_sms = [sms(0, "CHAI POINT"), sms(45, "CHAI POINT", tag="2")]
chai_rows = [row(0, "CHAI POINT", tag=f"row{i}") for i in (1, 2, 3)]
case("three statement rows against two SMS make three", chai_sms + chai_rows, 3, 0)
case("two SMS after three statement rows make three", chai_rows + chai_sms, 3, 0)

# 4. AI second opinion (fake model): it only orders and hints
pairs = [sms(0, "SHARMA STORES", amount=742_00), row(0, "SS RETAIL", amount=742_00),
         sms(10, "GUPTA DAIRY", amount=318_00), row(10, "CITY MART", amount=318_00),
         sms(20, "VERMA TRADERS", amount=529_00), row(20, "KK ENTERPRISE", amount=529_00)]


def opinion(a, b, same, reason, confidence=0.9):
    return {"a": a, "b": b, "opinion": {"samePayment": same, "sameMerchant": same, "confidence": confidence, "reason": reason}}


case("AI hints order likely-same first", pairs, 6, 3,
     ai=[opinion(0, 1, "yes", "merchant legal name"), opinion(4, 5, "no", "different merchant")],
     reviewOrder=[[0, 1], [2, 3], [4, 5]],
     hints=["On-device AI: probably the same payment (merchant legal name)", None,
            "On-device AI: probably two payments (different merchant)"])
case("AI never merges", pairs[:2], 2, 1, ai=[opinion(0, 1, "yes", "merchant legal name", 1.0)],
     hints=["On-device AI: probably the same payment (merchant legal name)"])

# 5. "Check for duplicates": card 7788 is linked to account 1234 only after both copies arrived
link = [{"after": 1, "card": "7788", "account": "1234"}]
planted = [sms(0, "BLUE TOKAI", acct="7788"), row(0, "BLUE TOKAI")]
case("scan finds a planted duplicate", planted, 2, 1, links=link, scan=True, found=1, merged=0)
case("scan merges only what the balance proves",
     [sms(0, "THIRD WAVE", acct="7788", bal=4000_00), row(0, "THIRD WAVE ROASTERS", bal=4000_00)],
     1, 0, links=link, scan=True, found=0, merged=1)
case("scan leaves consecutive balances alone",
     [sms(0, "BLUE TOKAI", acct="7788", bal=4000_00), row(0, "BLUE TOKAI", bal=3500_00)],
     2, 0, links=link, scan=True, found=0, merged=0)
case("scan does not ask again about an answered pair",
     [sms(0, "SHARMA STORES"), row(0, "SS RETAIL")], 2, 0,
     answers=[{"after": 1, "accept": False}], scan=True, found=0, merged=0)

out = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "duplicates.json")
with open(out, "w") as f:
    f.write('{\n  "version": 1,\n  "zone": "Asia/Kolkata",\n  "cases": [\n')
    blocks = []
    for c in cases:
        lines = [f'    {{\n      "name": {json.dumps(c["name"])},\n      "records": [']
        lines.append(",\n".join("        " + json.dumps(r) for r in c["records"]))
        lines.append("      ],")
        for k in ("links", "answers", "ai", "scan"):
            if k in c:
                lines.append(f'      "{k}": {json.dumps(c[k])},')
        lines.append(f'      "expected": {json.dumps(c["expected"])}\n    }}')
        blocks.append("\n".join(lines))
    f.write(",\n".join(blocks) + "\n  ]\n}\n")
print(len(cases), "cases")
