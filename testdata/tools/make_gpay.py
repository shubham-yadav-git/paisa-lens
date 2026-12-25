# Writes testdata/gpay/*.txt and expected.json (fake names and ids). layout-report.json is kept by hand.
import json, os, sys
root = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..")
d = os.path.join(root, "testdata/gpay"); os.makedirs(d, exist_ok=True)
HEAD = "Transaction statement\n9000000000, someone@example.com\nTransaction statement period\n01 June 2026 - 30 November 2026\n"
COLS = "Date & time Transaction details Amount\n"
NOTE = "Note: This statement reflects payments made by you on the Google Pay app. Self transfer payments are not included in the total money paid and\nreceived. Any payments transactions and activity deleted from your Google Account will not show up in this statement.\n"
fx = {}
def R(a, dr, kind, cp, acct, ref, when):
    return {"amountPaise": a, "direction": "DEBIT" if dr == "D" else "CREDIT", "kind": kind, "counterparty": cp, "accountLast4": acct, "ref": ref, "when": when}
def P(a, cp, acct, ref, when): return R(a, "D", "PAYMENT", cp, acct, ref, when)
def add(name, text, rows, about, head=HEAD + COLS, skipped=0, status=0, sent=None, received=None, mismatch=False, reader="gpay", notEnglish=False):
    fx[name] = {"about": about, "reader": reader, "rows": rows, "skipped": skipped, "skippedStatus": status,
                "expectedSent": sent, "expectedReceived": received, "mismatch": mismatch, "notEnglish": notEnglish}
    open(os.path.join(d, name + ".txt"), "w", encoding="utf-8").write(head + text)
def block(date, time, kind, idline, own, amount):
    return "".join(l + "\n" for l in [date, time, kind, idline, own, amount] if l is not None)
SBI = "Paid by State Bank of India 1111"

labels = ["UPI Transaction ID: 700000000001", "UPI transaction ID: 700000000002", "UPI Txn ID 700000000003", "UPI Ref No 700000000004",
          "UPI Ref. No. 700000000005", "Transaction ID: 700000000006", "UTR: 700000000007", "UTR No. 700000000008",
          "UPI Transaction ID:\n700000000009", None]
add("id-labels", "".join(block("%02d Jun, 2026" % (i+1), "10:00 AM", "Paid to SHOP %s" % "ABCDEFGHIJ"[i], l, SBI, "₹%d" % (100+i)) for i, l in enumerate(labels)),
    [P((100+i)*100, "SHOP %s" % "ABCDEFGHIJ"[i], "1111", None if i == 9 else "7000000000%02d" % (i+1), "2026-06-%02d 10:00" % (i+1)) for i in range(10)],
    "every transaction id label, the value on the next line, and a row with none")

dates = ["01 Jun, 2026", "2 Jun 2026", "03 June 2026", "Jun 4, 2026", "June 05, 2026", "06/06/2026", "07-06-2026", "2026-06-08", "9 Sept 2026", "10 September, 2026"]
iso = ["2026-06-01", "2026-06-02", "2026-06-03", "2026-06-04", "2026-06-05", "2026-06-06", "2026-06-07", "2026-06-08", "2026-09-09", "2026-09-10"]
add("dates", "".join(block(x, "10:00 AM", "Paid to DATE SHOP", "UPI Transaction ID: 7100000000%02d" % i, SBI, "₹10") for i, x in enumerate(dates)),
    [P(1000, "DATE SHOP", "1111", "7100000000%02d" % i, v + " 10:00") for i, v in enumerate(iso)], "every date spelling; the period line is not a row")

times = [("08:21 PM", "20:21"), ("8:21 pm", "20:21"), ("08:21PM", "20:21"), ("20:21", "20:21"), ("20:21:05", "20:21"), ("12:05 AM", "00:05"), ("12:05 PM", "12:05"), (None, None)]
add("times", "".join(block("%02d Jun, 2026" % (i+1), t[0], "Paid to TIME SHOP", "UPI Transaction ID: 7200000000%02d" % i, SBI, "₹10") for i, t in enumerate(times))
    + "09 Jun, 2026 07:45 PM\nPaid to TIME SHOP\nUPI Transaction ID: 720000000008\n" + SBI + "\n₹10\n",
    [P(1000, "TIME SHOP", "1111", "7200000000%02d" % i, "2026-06-%02d" % (i+1) + ((" " + t[1]) if t[1] else "")) for i, t in enumerate(times)]
    + [P(1000, "TIME SHOP", "1111", "720000000008", "2026-06-09 19:45")], "every time spelling, none, and date with time on one line")

add("time-before-date", "".join("%s\n%02d Jun, 2026\nPaid to EARLY BIRD\nUPI Transaction ID: 7300000000%02d\n%s\n₹%d\n" % (t, i+1, i, SBI, 20+i) for i, t in enumerate(["06:10 AM", "07:20 AM", "09:30 PM"])),
    [P((20+i)*100, "EARLY BIRD", "1111", "7300000000%02d" % i, "2026-06-%02d %s" % (i+1, t)) for i, t in enumerate(["06:10", "07:20", "21:30"])], "the time printed above the date")

amts = [("₹2,000", 200000), ("₹ 2,000.00", 200000), ("₹2000.5", 200050), ("Rs. 2,000", 200000), ("Rs 2000", 200000), ("INR 2,000.00", 200000), ("₹1,00,000.00", 10000000), ("₹0.50", 50)]
add("amounts", "".join(block("%02d Jun, 2026" % (i+1), "10:00 AM", "Paid to AMOUNT SHOP", "UPI Transaction ID: 7400000000%02d" % i, SBI, a[0]) for i, a in enumerate(amts)),
    [P(a[1], "AMOUNT SHOP", "1111", "7400000000%02d" % i, "2026-06-%02d 10:00" % (i+1)) for i, a in enumerate(amts)], "rupee spellings and Indian grouping")

gl = ["` 1,500", "Ò1,500", "\uFFFD1,500", "?1,500", "₨ 1,500", "1,500", "1500"]
add("glyphs", "".join(block("%02d Jun, 2026" % (i+1), "10:00 AM", "Paid to GLYPH SHOP", "UPI Transaction ID: 7500000000%02d" % i, SBI, a) for i, a in enumerate(gl))
    + "08 Jun, 2026 Paid to GLYPH SHOP 1,500\n10:00 AM UPI Transaction ID: 750000000007\n" + SBI + "\n",
    [P(150000, "GLYPH SHOP", "1111", "7500000000%02d" % i, "2026-06-%02d 10:00" % (i+1)) for i in range(8)], "the rupee sign extracted as another character, or lost")

add("payee-digits", "01 Jun, 2026 Paid to SHOP 24 750\n10:00 AM UPI Transaction ID: 760000000001\nPaid by State Bank of India 1111\n"
    "02 Jun, 2026\n10:00 AM\nPaid to 9876500000\nUPI Transaction ID: 760000000002\nPaid by State Bank of India 1111\n300\n"
    "03 Jun, 2026\n10:00 AM\nSelf transfer to Kotak Mahindra Bank 2222\nUPI Transaction ID: 760000000003\nPaid by State Bank of India 1111\n",
    [P(75000, "SHOP 24", "1111", "760000000001", "2026-06-01 10:00"), P(30000, "9876500000", "1111", "760000000002", "2026-06-02 10:00")],
    "digits in names are not amounts; a self transfer's account number is never its amount", skipped=1)

add("signs", "01 Jun, 2026\n10:00 AM\nCorner Store\nUPI Transaction ID: 770000000001\n- ₹120\n"
    "02 Jun, 2026\n10:00 AM\nOffice Canteen\nUPI Transaction ID: 770000000002\n+₹80\n"
    "03 Jun, 2026\n10:00 AM\nMetro Card\nUPI Transaction ID: 770000000003\n−₹45\n"
    "04 Jun, 2026\n10:00 AM\nReceived from ASHA SINGH\nUPI Transaction ID: 770000000004\n-₹10\n"
    "05 Jun, 2026\n10:00 AM\nMystery Line\nUPI Transaction ID: 770000000005\n₹99\n",
    [P(12000, "Corner Store", None, "770000000001", "2026-06-01 10:00"), R(8000, "C", "PAYMENT", "Office Canteen", None, "770000000002", "2026-06-02 10:00"),
     P(4500, "Metro Card", None, "770000000003", "2026-06-03 10:00"), R(1000, "C", "PAYMENT", "ASHA SINGH", None, "770000000004", "2026-06-04 10:00")],
    "a sign gives the direction only without a kind phrase; neither means skipped", skipped=1)

kinds = [("Paid to RAVI KUMAR", "D", "RAVI KUMAR"), ("Sent to RAVI KUMAR", "D", "RAVI KUMAR"), ("Money sent to RAVI KUMAR", "D", "RAVI KUMAR"),
         ("Received from ASHA SINGH", "C", "ASHA SINGH"), ("Money received from ASHA SINGH", "C", "ASHA SINGH")]
rows = [R(1000, k[1], "PAYMENT", k[2], "2222" if k[1] == "C" else "1111", "7800000000%02d" % i, "2026-06-%02d 10:00" % (i+1)) for i, k in enumerate(kinds)]
body = "".join(block("%02d Jun, 2026" % (i+1), "10:00 AM", k[0], "UPI Transaction ID: 7800000000%02d" % i, "Paid to Kotak Mahindra Bank 2222" if k[1] == "C" else SBI, "₹10") for i, k in enumerate(kinds))
body += block("06 Jun, 2026", "10:00 AM", "Self transfer to Kotak Mahindra Bank 2222", "UPI Transaction ID: 780000000006", SBI, "₹500")
body += block("07 Jun, 2026", "10:00 AM", "Self transfer from State Bank of India 1111", "UPI Transaction ID: 780000000007", "Paid to Kotak Mahindra Bank 2222", "₹600")
rows += [P(50000, "Self transfer to Kotak Mahindra Bank XX2222", "1111", "780000000006", "2026-06-06 10:00"),
         R(60000, "C", "PAYMENT", "Self transfer from State Bank of India XX1111", "2222", "780000000007", "2026-06-07 10:00")]
add("kinds", body, rows, "money in, money out and self transfers")

body = block("01 Jun, 2026", "10:00 AM", "Refund from Online Mart", "UPI Transaction ID: 790000000001", "Paid to Kotak Mahindra Bank 2222", "₹250")
body += block("02 Jun, 2026", "10:00 AM", "Refunded by Ticket Desk", "UPI Transaction ID: 790000000002", "Credited to Kotak Mahindra Bank 2222", "₹99")
body += block("03 Jun, 2026", "10:00 AM", "Cashback from Google Pay rewards", "UPI Transaction ID: 790000000003", "Received in Kotak Mahindra Bank 2222", "₹5")
body += block("04 Jun, 2026", "10:00 AM", "Received from Google Pay Rewards", "UPI Transaction ID: 790000000004", "Paid to Kotak Mahindra Bank 2222", "₹7")
body += block("05 Jun, 2026", "10:00 AM", "Reward", "Transaction ID: GPAY790005", None, "₹3")
body += block("06 Jun, 2026", "10:00 AM", "Paid to City Power (Bill payment)", "UPI Transaction ID: 790000000006", SBI, "₹1,200")
body += block("07 Jun, 2026", "10:00 AM", "Paid to Fast Mobile (Recharge)", "UPI Transaction ID: 790000000007", SBI, "₹299")
body += block("08 Jun, 2026", "10:00 AM", "Paid via card", None, None, "₹150")
body += block("09 Jun, 2026", "10:00 AM", "Paid to Book Nook", "Google Transaction ID: CICAgOD790009", "Paid via HDFC Bank Credit Card XXXX4321", "₹450")
add("refunds-cashback-bills", body, [
    R(25000, "C", "REFUND", "Online Mart", "2222", "790000000001", "2026-06-01 10:00"), R(9900, "C", "REFUND", "Ticket Desk", "2222", "790000000002", "2026-06-02 10:00"),
    R(500, "C", "CASHBACK", "Google Pay rewards", "2222", "790000000003", "2026-06-03 10:00"), R(700, "C", "CASHBACK", "Google Pay Rewards", "2222", "790000000004", "2026-06-04 10:00"),
    R(300, "C", "CASHBACK", "Cashback", None, "GPAY790005", "2026-06-05 10:00"), P(120000, "City Power", "1111", "790000000006", "2026-06-06 10:00"),
    P(29900, "Fast Mobile", "1111", "790000000007", "2026-06-07 10:00"), P(15000, "Card payment", None, None, "2026-06-08 10:00"),
    P(45000, "Book Nook", "4321", "CICAGOD790009", "2026-06-09 10:00")], "refunds, rewards, billers, card payments")

body = ""
for i, s in enumerate(["Failed", "Pending", "Declined", "Cancelled", "Expired", "Reversed"]):
    body += block("%02d Jun, 2026" % (i+1), "10:00 AM", "Paid to STATUS SHOP", "UPI Transaction ID: 8000000000%02d" % i, SBI, "₹10\n" + s)
body += block("07 Jun, 2026", "10:00 AM", "Paid to STATUS SHOP", "UPI Transaction ID: 800000000007", SBI, "₹10 Failed")
body += block("08 Jun, 2026", "10:00 AM", "Paid to STATUS SHOP", "UPI Transaction ID: 800000000008", "Payment failed", "₹10")
body += block("09 Jun, 2026", "10:00 AM", "Paid to STATUS SHOP (Pending)", "UPI Transaction ID: 800000000009", SBI, "₹10")
body += block("10 Jun, 2026", "10:00 AM", "Paid to Pending Cafe", "UPI Transaction ID: 800000000010", SBI, "₹10")
add("status", body, [P(1000, "Pending Cafe", "1111", "800000000010", "2026-06-10 10:00")], "payments that moved no money are counted, not imported", status=9)

add("status-inline", "01 Jun, 2026 Paid to STATUS SHOP Failed ₹10\n10:00 AM UPI Transaction ID: 800000000201\n" + SBI + "\n"
    "02 Jun, 2026 Paid to Rs 10 Store ₹250\n10:00 AM UPI Transaction ID: 800000000202\n" + SBI + "\nNote: rent for June\n",
    [P(25000, "Rs 10 Store", "1111", "800000000202", "2026-06-02 10:00")], "a status on the payment's own line; a price inside a name", status=1)

add("all-failed", block("01 Jun, 2026", "10:00 AM", "Paid to STATUS SHOP", "UPI Transaction ID: 800000000101", SBI, "₹10\nFailed"), [], "nothing completed", status=1)

owns = [("Paid by State Bank of India 1111", "1111"), ("Paid by State Bank of India XXXXXX1234", "1234"), ("Debited from HDFC Bank XX4444", "4444"),
        ("Paid by XXXXXX5555", "5555"), ("Debited from: Axis Bank ••6666", "6666"), ("Paid by UPI Lite", None), (None, None)]
body = "".join(block("%02d Jun, 2026" % (i+1), "10:00 AM", "Paid to OWN SHOP", "UPI Transaction ID: 8100000000%02d" % i, o[0], "₹10") for i, o in enumerate(owns))
rows = [P(1000, "OWN SHOP", o[1], "8100000000%02d" % i, "2026-06-%02d 10:00" % (i+1)) for i, o in enumerate(owns)]
for j, (o, a) in enumerate([("Credited to Kotak Mahindra Bank 2222", "2222"), ("Received in Kotak Mahindra Bank XXXXXX3333", "3333"), ("Paid to Kotak Mahindra Bank 2459", "2459")]):
    body += block("%02d Jul, 2026" % (j+1), "10:00 AM", "Received from ASHA SINGH", "UPI Transaction ID: 8100000001%02d" % j, o, "₹10")
    rows.append(R(1000, "C", "PAYMENT", "ASHA SINGH", a, "8100000001%02d" % j, "2026-07-%02d 10:00" % (j+1)))
add("own-account", body, rows, "the user's own account on each row")

add("one-line", "01 Jun, 2026 08:21 PM Paid to RAVI KUMAR UPI Transaction ID: 820000000001 Paid by State Bank of India 1111 ₹2,000\n"
    "02 Jun, 2026 Received from ASHA SINGH ₹5,000 07:29 AM UPI Transaction ID: 820000000002 Paid to Kotak Mahindra Bank 2222\n"
    "08:00 03/06/2026 Paid to CORNER SHOP INR 40\n"
    "04 Jun, 2026 Self transfer to Kotak Mahindra Bank 2222 UPI Transaction ID: 820000000004 Paid by State Bank of India 1111 ₹100\n",
    [P(200000, "RAVI KUMAR", "1111", "820000000001", "2026-06-01 20:21"), R(500000, "C", "PAYMENT", "ASHA SINGH", "2222", "820000000002", "2026-06-02 07:29"),
     P(4000, "CORNER SHOP", None, None, "2026-06-03 08:00"), P(10000, "Self transfer to Kotak Mahindra Bank XX2222", "1111", "820000000004", "2026-06-04 10:00".replace(" 10:00", ""))],
    "everything about a payment on one line")

add("wrapped-names", block("01 Jun, 2026", "10:00 AM", "Paid to SUNRISE GENERAL STORES AND\nPROVISIONS", "UPI Transaction ID: 830000000001", SBI, "₹10")
    + block("02 Jun, 2026", "10:00 AM", "Paid to\nMOONLIGHT BAKERY", "UPI Transaction ID: 830000000002", SBI, "₹20")
    + "03 Jun, 2026 Paid to BLUE RIVER HOSPITALITY ₹30\n10:00 AM PRIVATE LIMITED\nUPI Transaction ID: 830000000003\n" + SBI + "\n"
    + block("04 Jun, 2026", "10:00 AM", "Received from GREEN VALLEY\nFARMS", None, None, "₹40"),
    [P(1000, "SUNRISE GENERAL STORES AND PROVISIONS", "1111", "830000000001", "2026-06-01 10:00"), P(2000, "MOONLIGHT BAKERY", "1111", "830000000002", "2026-06-02 10:00"),
     P(3000, "BLUE RIVER HOSPITALITY PRIVATE LIMITED", "1111", "830000000003", "2026-06-03 10:00"), R(4000, "C", "PAYMENT", "GREEN VALLEY FARMS", None, None, "2026-06-04 10:00")],
    "counterparty names that wrap onto a second line")

brk = "Note: This statement reflects payments made by you on the Google Pay app.\nreceived. Any payments transactions and activity deleted will not show up.\nPage 1 of 2\nTransaction statement\nTEST PERSON\n9000000000, someone@example.com\n" + COLS
add("page-break", "01 Jun, 2026\n10:00 AM\nPaid to RAVI KUMAR\n" + brk + "UPI Transaction ID: 840000000001\nPaid by State Bank of India 1111\n₹5,000\n\n   \n~~~\n"
    "02 Jun, 2026\n" + brk.replace("1 of 2", "2 of 4") + "11:00 AM\nReceived from ASHA SINGH\nUPI Transaction ID: 840000000002\nPaid to Kotak Mahindra Bank 2222\n₹70\nPage 4 of 4\n",
    [P(500000, "RAVI KUMAR", "1111", "840000000001", "2026-06-01 10:00"), R(7000, "C", "PAYMENT", "ASHA SINGH", "2222", "840000000002", "2026-06-02 11:00")],
    "a payment split by page furniture", head="Transaction statement\nTEST PERSON\n9000000000, someone@example.com\nTransaction statement period\n01 June 2026 - 30 November 2026\nSent\n₹5,000\nReceived\n₹70\n" + COLS, sent=500000, received=7000)

two = (block("01 Jun, 2026", "10:00 AM", "Paid to RAVI KUMAR", "UPI Transaction ID: 850000000001", SBI, "₹2,000")
       + block("02 Jun, 2026", "10:00 AM", "Received from ASHA SINGH", "UPI Transaction ID: 850000000002", "Paid to Kotak Mahindra Bank 2222", "₹5,000")
       + block("03 Jun, 2026", "10:00 AM", "Self transfer to Kotak Mahindra Bank 2222", "UPI Transaction ID: 850000000003", SBI, "₹9,000"))
tworows = [P(200000, "RAVI KUMAR", "1111", "850000000001", "2026-06-01 10:00"), R(500000, "C", "PAYMENT", "ASHA SINGH", "2222", "850000000002", "2026-06-02 10:00"),
           P(900000, "Self transfer to Kotak Mahindra Bank XX2222", "1111", "850000000003", "2026-06-03 10:00")]
def H(x): return "Transaction statement\nTransaction statement period\n01 June 2026 - 30 June 2026\n" + x + COLS
add("totals-match", two, tworows, "header totals that agree (self transfers left out)", head=H("Sent ₹2,000\nReceived ₹5,000\n"), sent=200000, received=500000)
add("totals-mismatch", two, tworows, "header totals that don't agree", head=H("Total sent\n₹2,500\nMoney received: ₹5,000.00\n"), sent=250000, received=500000, mismatch=True)
add("totals-columns", two, tworows, "Sent and Received side by side", head=H("Sent Received\n₹2,000 ₹5,000\n"), sent=200000, received=500000)
add("totals-stacked", two, tworows, "both labels, then both amounts", head=H("Money sent\nMoney received\n₹2,000\n₹5,000\n"), sent=200000, received=500000)

add("unreadable", block("01 Jun, 2026", "10:00 AM", "Paid to RAVI KUMAR", "UPI Transaction ID: 860000000001", SBI, "₹2,000")
    + block("02 Jun, 2026", "10:00 AM", "Paid to NO AMOUNT SHOP", "UPI Transaction ID: 860000000002", SBI, None),
    [P(200000, "RAVI KUMAR", "1111", "860000000001", "2026-06-01 10:00")], "a row without an amount", head=H("Sent ₹2,100\nReceived ₹0\n"), skipped=1, sent=210000, received=0, mismatch=True)

add("squished", "01Jun,2026\n08:21PM\nPaidtoRAVIKUMAR\nUPITransactionID:870000000001\nPaidbyStateBankofIndia1111\n₹2,000\n"
    "02Jun,2026 ReceivedfromASHASINGH ₹5,000\n07:29AM UPITransactionID:870000000002\nPaidtoKotakMahindraBank2222\n"
    "03Jun,2026\n12:05AM\nSelftransfertoKotakMahindraBank2222\nUPITransactionID:870000000003\nPaidbyStateBankofIndia1111\n₹10,000\n",
    [P(200000, "RAVIKUMAR", "1111", "870000000001", "2026-06-01 20:21"), R(500000, "C", "PAYMENT", "ASHASINGH", "2222", "870000000002", "2026-06-02 07:29"),
     P(1000000, "Self transfer to KotakMahindraBank XX2222", "1111", "870000000003", "2026-06-03 00:05")], "text whose spaces were lost in extraction",
    head="Transactionstatement\nDate&timeTransactiondetailsAmount\n")

nb, zw, shy = "\u00a0", "\u200b", "\u00ad"
add("odd-spaces", "01\u00a0Jun,\u202f2026\n08:21\u00a0PM\nPaid\u00a0to\tRAVI\u2009 KU%sMAR\nUPI\u00a0Trans%saction ID:%s 880000000001\nPaid by State Bank of India\u00a01111\n₹\u00a02,0\u200d00\n" % (zw, shy, nb),
    [P(200000, "RAVI KUMAR", "1111", "880000000001", "2026-06-01 20:21")], "NBSP, tabs, zero-width characters, soft hyphens")

add("plain-kinds-only", "".join("%02d Jun, 2026\nPaid to PLAIN SHOP\n₹%d\n" % (i, i) for i in (1, 2, 3)),
    [P(i*100, "PLAIN SHOP", None, None, "2026-06-%02d" % i) for i in (1, 2, 3)], "no title, ids or totals: three payment blocks are enough", head="")
add("mention", "Google Pay\n01 Jun, 2026\nPaid to PLAIN SHOP\nPaid by State Bank of India 1111\n₹15\n", [P(1500, "PLAIN SHOP", "1111", None, "2026-06-01")], "the Google Pay name and one payment", head="")

add("hindi", "लेन-देन का विवरण\n01 जून, 2026\nरवि कुमार को भुगतान किया\n₹2,000\n", [], "a statement in Hindi", head="", reader="bank", notEnglish=True)
add("bank-narration", "Statement of account\nDate Narration Withdrawal Amt. Deposit Amt. Closing Balance\n01/06/2026 UPI-GOOGLE PAY-gpay@okaxis-Sent to friend 450.00 49,550.00\n"
    "02/06/2026 UPI-GPAY-Paid to shop 100.00 49,450.00\n03/06/2026 UPI-GOOGLE PAY-Received from friend 50.00 49,500.00\n",
    [R(45000, "D", "PAYMENT", None, None, None, "2026-06-01"), R(10000, "D", "PAYMENT", None, None, None, "2026-06-02"), R(5000, "C", "PAYMENT", None, None, None, "2026-06-03")],
    "a bank statement that only mentions Google Pay", head="Opening Balance 50,000.00\n", reader="bank")
add("bank-wrapped",
    "01/06/2026 UPI/DR/436500000001/\nGOOGLE PAY/friend 450.00 Dr\n02/06/2026 UPI/DR/436500000002/\nPaid to shop 100.00 Dr\n03/06/2026 UPI/CR/436500000003/\nRefund from GOOGLE PAY 50.00 Cr\n",
    [R(45000, "D", "PAYMENT", None, None, None, "2026-06-01"), R(10000, "D", "PAYMENT", None, None, None, "2026-06-02"), R(5000, "C", "PAYMENT", None, None, None, "2026-06-03")],
    "a bank statement whose wrapped narrations name Google Pay and look like payment lines", head="Date Narration Amount\n", reader="bank")

add("phonepe", "Jun 01, 2026\n08:21 PM\nPaid to RAVI KUMAR DEBIT ₹200\nTransaction ID T2606012021\nUTR No. 890000000001\nPaid by XXXXXX1111\n"
    "Jun 02, 2026\n08:21 PM\nReceived from Google Pay user CREDIT ₹50\nTransaction ID T2606022021\nUTR No. 890000000002\nCredited to XXXXXX1111\n",
    [P(20000, "RAVI KUMAR", "1111", "890000000001", "2026-06-01 20:21"), R(5000, "C", "PAYMENT", "Google Pay user", "1111", "890000000002", "2026-06-02 20:21")],
    "PhonePe keeps its own reader", head="Transaction Statement for 9000000000\n", reader="phonepe")

L="01 Jul, 2026\n08:21 PM\nPaid to VERY LONG MERCHANT NAME\nPRIVATE LIMITED\nUPI Transaction ID: 600000000009\nPaid by State Bank of India 1111\n₹99\n02 Jul, 2026\n09:00 AM\nPaid to CORNER SHOP\nPaid by State Bank of India 1111\n₹12.50\n03 Jul, 2026\nUPI Transaction ID: 600000000010\nPaid to X SHOP\n₹5\n"
add("legacy-rows", L, [P(9900,"VERY LONG MERCHANT NAME PRIVATE LIMITED","1111","600000000009","2026-07-01 20:21"), P(1250,"CORNER SHOP","1111",None,"2026-07-02 09:00"), P(500,"X SHOP",None,"600000000010","2026-07-03")],
    "rows the previous reader already imported: their text and hash must not change", head=COLS)
names = [("Paid to UTR TRANSPORT", "UTR TRANSPORT"), ("Paid to REF CAFE", "REF CAFE"), ("Paid to Ref No Traders", "Ref No Traders"),
         ("Self transfer to Kotak Mahindra Bank", None), ("Paid to Cafe 24:7", "Cafe 24:7"), ("Paid to - Dash Co", "Dash Co"), ("Paid to A & Sons,", "A & Sons")]
for i, (line, cp) in enumerate(names):
    ref = "61000000000%d" % i
    L2 = "%02d Jul, 2026\n08:21 PM\n%s\n%sUPI Transaction ID: %s\nPaid by Satellite Bank 1111\n₹5\n" % (i+4, line, "SECOND LINE\n" if cp is None else "", ref)
    open(os.path.join(d, "legacy-rows.txt"), "a", encoding="utf-8").write(L2)
    desc = "Self transfer to Kotak Mahindra Bank XX" if cp is None else line
    fx["legacy-rows"]["rows"].append(P(500, desc if cp is None else cp, "1111", ref, "2026-07-%02d 20:21" % (i+4)))
for row, (raw, h) in zip(fx["legacy-rows"]["rows"], [
  ("gpay 600000000009 2026-07-01 20:21 Paid to VERY LONG MERCHANT NAME by State Bank of India XX1111 99.00","93b8cd419e79b8664d933731abb73ae0c89da5c6080d36961384b1793fbf729d"),
  ("gpay 2026-07-02 09:00 Paid to CORNER SHOP by State Bank of India XX1111 12.50","834f2ff6f84b68a7137adf6dfc243feb9ef3b2f71e1c419ffebcce2d3231b065"),
  ("gpay 600000000010 2026-07-03 12:00 Paid to X SHOP 5.00","28bc753c299803d2f9e12cf2151cbf5591049f18bf44b902f6a274493e235441")]):
    row["raw"]=raw; row["rawHash"]=h
PINNED = [
 ("gpay 600000000001 2026-06-02 20:21 Paid to RAVI KUMAR by State Bank of India XX1111 2000.00","dcb94752011ff94c0ef8fc56ff7496c71cb90734be7b344a40aa70943014fd81"),
 ("gpay 600000000002 2026-06-05 07:29 Received from ASHA SINGH to Kotak Mahindra Bank XX2222 5000.00","250cd53e05aaa7da52b210ba492c0207c8e252fc4ba33f0fdd2cdb4d2d3c9ddd"),
 ("gpay 600000000003 2026-06-10 00:05 Self transfer to Kotak Mahindra Bank XX2222 by State Bank of India XX1111 10000.00","ce65b611e2c9f025b964e2f799676e23d91d8ef86bce0eecf1a35744d68ce5ba"),
 ("gpay 600000000004 2026-06-21 13:36 Paid to Policy Insurance Brokers by Kotak Mahindra Bank XX2222 450.50","026037573715ee3474ac396eb51aed597a1f2500b48ba470c9105e0961079b34")]
# Row text and hash were reviewed once and are pinned in expected.json, so both apps are held to the
# same bytes; they are carried over here. A new or changed row has none until added by hand.
path = os.path.join(d, "expected.json")
old = json.load(open(path, encoding="utf-8"))["cases"] if os.path.exists(path) else {}
for name, c in fx.items():
    prior = {r["ref"] or r["when"]: r for r in old.get(name, {}).get("rows", [])}
    for row in c["rows"]:
        p = prior.get(row["ref"] or row["when"], {})
        for k in ("raw", "rawHash"):
            if k not in row and k in p: row[k] = p[k]
json.dump({"_about": "Google Pay statement PDF text in the variations both apps must read alike. Fake names and ids. 'when' has no time when the statement prints none.", "cases": fx, "pinned": [{"raw": a, "rawHash": b} for a, b in PINNED]},
          open(os.path.join(d, "expected.json"), "w", encoding="utf-8"), ensure_ascii=False, indent=1)
print(len(fx))
