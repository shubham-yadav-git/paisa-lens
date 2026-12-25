"""Writes testdata/explain.json (docs/specs/explain-transaction.md, "Shared files"). Run from anywhere:
python3 testdata/tools/make_explain.py. Expected lines are written by hand from the spec."""
import json, os
from datetime import date, datetime, timedelta, timezone

IST = timezone(timedelta(hours=5, minutes=30))
BASE = datetime(2026, 12, 10, 10, 0, tzinfo=IST)
NOW = int(datetime(2026, 12, 25, 12, 0, tzinfo=IST).timestamp() * 1000)
DAY = 24 * 60
SENDERS = {"SMS": "AD-HDFCBK", "NOTIFICATION": "com.phonepe.app", "STATEMENT": "hdfc.pdf"}


def ms(minutes):
    return int((BASE + timedelta(minutes=minutes)).timestamp() * 1000)


def epoch_day(y, m, d):
    return (date(y, m, d) - date(1970, 1, 1)).days


def rec(source, minutes, who, amount=450_00, acct="1234", ref=None, bal=None, direction="DEBIT", kind="PAYMENT",
        sender=None, channel="UPI", ai=False):
    at = BASE + timedelta(minutes=minutes)
    timed = source != "STATEMENT"
    if not timed:
        at = at.replace(hour=12, minute=0)
    raw = f"{source} {who} {amount} {direction} {at:%d/%m/%y}" + (f" {at:%H:%M}" if timed else "")
    r = {"source": source, "sender": sender or SENDERS[source], "timestamp": int(at.timestamp() * 1000),
         "amountPaise": amount, "direction": direction, "kind": kind, "channel": channel, "ref": ref,
         "accountLast4": acct, "counterparty": who, "balancePaise": bal, "raw": raw, "timeKnown": timed}
    if ai:
        r["ai"] = True
    return r


def sms(minutes, who, **kw):
    return rec("SMS", minutes, who, **kw)


def note(minutes, who, **kw):
    return rec("NOTIFICATION", minutes, who, **kw)


def row(minutes, who, **kw):
    return rec("STATEMENT", minutes, who, **kw)


def line(kind, *contains):
    return {"kind": kind, "contains": list(contains)}


cases = []


def case(name, records, subject=0, lines=None, **extra):
    c = {"name": name, "records": records, "subject": subject}
    c.update({k: v for k, v in extra.items() if v is not None})
    if lines is not None:
        c["lines"] = lines
    cases.append(c)


FOOD = [line("counted", "Counted as spending in Food & dining"), line("category", "Food & dining, from merchant Swiggy"),
        line("account", "HDFC ••1234")]
SHARMA = [line("counted", "Counted as spending in Other"), line("category", "Other"), line("account", "HDFC ••1234")]

case("single SMS", [sms(0, "SWIGGY")],
     lines=[line("source", "Bank SMS from HDFCBK", "10 Dec, 10:00 am")] + FOOD)

case("read by on-device AI", [sms(0, "SWIGGY", ai=True)],
     lines=[line("source", "Bank SMS from HDFCBK"), line("source", "Read by on-device AI")] + FOOD)

case("merged SMS and statement by reference",
     [sms(0, "SWIGGY", ref="436512340007"), row(0, "SWIGGY", ref="436512340007")],
     lines=[line("source", "Bank SMS from HDFCBK"), line("source", "HDFC statement (hdfc.pdf)", "10 Dec"),
            line("merge_reason", "Same UPI reference 436512340007")] + FOOD)

case("merged by balance",
     [sms(0, "SHARMA STORES", bal=9000_00), row(0, "SS RETAIL", bal=9000_00)],
     lines=[line("source", "Bank SMS"), line("source", "statement"),
            line("merge_reason", "Same balance after payment (₹9,000)")] + SHARMA)

case("merged by merchant alias",
     [sms(0, "SWIGGY"), row(0, "BUNDL TECHNOLOGIES")],
     lines=[line("source", "Bank SMS"), line("source", "statement"),
            line("merge_reason", "Same day, amount and merchant (Swiggy = Bundl Technologies)")] + FOOD)

case("user-confirmed merge",
     [sms(0, "SHARMA STORES"), row(0, "SS RETAIL")], actions=[{"do": "answer", "accept": True}],
     lines=[line("source", "Bank SMS"), line("source", "statement"), line("merge_reason", "You confirmed same payment")] + SHARMA)

case("merge from before reasons were recorded",
     [sms(0, "SWIGGY"), row(0, "BUNDL TECHNOLOGIES")], actions=[{"do": "forgetReasons"}],
     lines=[line("source", "Bank SMS"), line("source", "statement"),
            line("merge_reason", "Combined earlier (same amount, day and account)")] + FOOD)

case("transfer between own accounts",
     [sms(0, "SHUBHAM SAVINGS", amount=10000_00, ref="436512340100"),
      sms(1, None, amount=10000_00, acct="9876", ref="436512340100", direction="CREDIT", sender="AD-SBIINB")],
     lines=[line("source", "Bank SMS from HDFCBK"),
            line("counted", "Not counted: transfer between your accounts (HDFC ••1234 → SBI ••9876)"),
            line("category", "Own-account transfer"), line("account", "HDFC ••1234"),
            line("link", "Linked transfer: credit on SBI ••9876")])

case("card bill payment",
     [sms(0, "BILLDESK", amount=31200_00, channel="NETBANKING"),
      sms(60, None, amount=31200_00, acct="5566", direction="CREDIT", kind="BILL_PAYMENT", sender="AD-AXISBK", channel="CARD")],
     cardEvents=[{"cardLast4": "5566", "issuer": "Axis", "type": "STATEMENT", "amountPaise": 31200_00,
                  "timestamp": ms(-10 * DAY), "dueDay": epoch_day(2026, 12, 18)}],
     lines=[line("source", "Bank SMS"), line("counted", "Not counted: credit card bill payment for Axis ••5566"),
            line("category", "Credit card bill"), line("account", "HDFC ••1234"),
            line("link", "Paid toward Axis card statement of 30 Nov")])

case("account marked not mine", [sms(0, "SWIGGY", acct="3321", sender="JD-KOTAKB")],
     accounts=[{"last4": "3321", "nickname": "Mom's account", "mine": False}],
     lines=[line("source", "Bank SMS from KOTAKB"), line("counted", "Not counted: account marked not mine (Mom's account)"),
            line("category", "Food & dining"), line("account", "Mom's account (Kotak ••3321)")])

case("excluded by the user", [sms(0, "SWIGGY")], actions=[{"do": "exclude", "record": 0}],
     lines=[line("source"), line("counted", "Not counted: you excluded it"), line("category", "Food & dining"), line("account")])

case("refund link",
     [sms(0, "MYNTRA", amount=499_00, ref="436512340200"),
      sms(2 * DAY, "MYNTRA", amount=499_00, ref="436512340200", direction="CREDIT", kind="REFUND")], subject=1,
     lines=[line("source"), line("counted", "Refund: reduces spending"), line("category", "Refunds & cashback"), line("account"),
            line("link", "Refund of ₹499 Myntra on 10 Dec")])

case("recurring", [sms(-30 * DAY * k, "NETFLIX", amount=649_00, ref=str(436512340300 + k)) for k in range(5, -1, -1)], subject=5,
     lines=[line("source"), line("counted", "Entertainment"), line("category", "Entertainment, from merchant Netflix"),
            line("account"), line("recurring", "Part of a monthly pattern: Netflix about ₹649, 6 times")])

case("category locked by the user", [sms(0, "SWIGGY")],
     actions=[{"do": "category", "record": 0, "category": "SHOPPING", "all": False}],
     lines=[line("source"), line("counted", "Counted as spending in Shopping"), line("category", "Shopping, because you set it"),
            line("account")])

case("category set for every payment of the merchant", [sms(0, "SWIGGY"), sms(3 * DAY, "SWIGGY", ref="436512340400")],
     actions=[{"do": "category", "record": 0, "category": "GROCERIES", "all": True}], subject=1,
     lines=[line("source"), line("counted", "Groceries"), line("category", "because you set all Swiggy payments to Groceries"),
            line("account")])

case("reconciled", [sms(-20 * DAY, "SWIGGY")],
     actions=[{"do": "reconcile", "account": "1234", "throughDay": epoch_day(2026, 11, 30), "statement": "hdfc.pdf"}],
     lines=[line("source")] + FOOD + [line("reconciled", "Reconciled with HDFC statement through 30 Nov")])

case("open duplicate question",
     [sms(11 * 60 + 17, "SHARMA STORES"), note(11 * 60 + 20, "SS RETAIL", acct=None)],
     lines=[line("source")] + SHARMA + [line("question", "Possible duplicate of ₹450 SS Retail at 9:20 pm")])

# Per-transaction check. The linked card arrives after both copies, so only a re-check sees them.
case("check finds a planted duplicate",
     [sms(0, "BLUE TOKAI", acct="7788"), row(0, "BLUE TOKAI COFFEE")],
     actions=[{"do": "link", "card": "7788", "account": "1234"}],
     check={"suspects": [{"record": 1, "proven": False, "for": ["Same amount", "Same account", "Same day", "Same merchant"],
                          "against": []}], "ruledOut": []})

case("check labels a balance-proven duplicate",
     [sms(0, "THIRD WAVE", acct="7788", bal=40000_00), row(0, "THIRD WAVE ROASTERS", bal=40000_00)],
     actions=[{"do": "link", "card": "7788", "account": "1234"}],
     check={"suspects": [{"record": 1, "proven": True, "for": ["The balance shows one payment"], "against": []}], "ruledOut": []})

case("check rules out a consecutive payment by balance",
     [sms(-DAY, "SWIGGY", bal=9450_00), sms(0, "SWIGGY", bal=9000_00)], subject=1,
     check={"suspects": [], "ruledOut": [{"record": 0, "contains": ["₹450 Swiggy on 9 Dec: different day and the balance shows two payments"]}]})

case("AI summary with an invented amount is discarded", [sms(0, "SWIGGY")],
     summary={"model": "You spent ₹999 at Swiggy, counted as food.", "shown": False})

case("AI summary from the lines is shown", [sms(0, "SWIGGY", amount=649_00, bal=None)],
     actions=[{"do": "exclude", "record": 0}],
     summary={"model": "A bank SMS from HDFCBK on 10 Dec; you excluded it, so it is not counted.", "shown": True})

out = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "explain.json")
with open(out, "w", encoding="utf-8") as f:
    f.write('{\n  "version": 1,\n  "zone": "Asia/Kolkata",\n  "now": %d,\n  "cases": [\n' % NOW)
    f.write(",\n".join("    " + json.dumps(c, ensure_ascii=False) for c in cases))
    f.write("\n  ]\n}\n")
print(len(cases), "cases")
