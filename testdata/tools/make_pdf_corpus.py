import json, sys
# Same four transactions in every bank's layout. Opening balance 50,000.00.
TX = [  # (y, m, d, kind, amount, desc keyword pieces)
    (2026, 12, 1, "DR", 450.00, "SWIGGY"),
    (2026, 12, 2, "CR", 85000.00, "ACME"),
    (2026, 12, 3, "DR", 5000.00, "ATM"),
    (2026, 12, 5, "DR", 1299.00, "AMAZON"),
]
OPEN = 50000.00
MON = ["Jan","Feb","Mar","Apr","May","Jun","Jul","Aug","Sep","Oct","Nov","Dec"]

def inr(v):
    s = f"{v:.2f}"; whole, frac = s.split(".")
    if len(whole) > 3:
        head, tail = whole[:-3], whole[-3:]
        parts = []
        while len(head) > 2: parts.insert(0, head[-2:]); head = head[:-2]
        if head: parts.insert(0, head)
        whole = ",".join(parts + [tail])
    return f"{whole}.{frac}"

def balances():
    b = OPEN; out = []
    for t in TX:
        b = b - t[4] if t[3] == "DR" else b + t[4]
        out.append(b)
    return out

NARR = {  # realistic narrations per transaction, bank-agnostic style
    "SWIGGY": ("UPI/DR/436512345000/SWIGGY/YESB/swiggy@ybl/Payment", "UPI-SWIGGY-SWIGGY@YBL-YESB0YBLUPI-436512345000-PAYMENT"),
    "ACME": ("NEFT/CR/ACMEN26120200042/ACME PVT LTD/SALARY DEC", "NEFT CR-HDFC0000001-ACME PVT LTD-SALARY DEC-ACMEN26120200042"),
    "ATM": ("ATM WDL/ATM CASH 1234 MG ROAD BANGALORE", "NWD-XXXXXX1234-S1AW1234-MG ROAD BANGALORE"),
    "AMAZON": ("POS/AMAZON PAY INDIA/436512399999", "POS 512345XXXXXX1234 AMAZON PAY INDIA"),
}

def d_slash(y, m, d, yy=False): return f"{d:02d}/{m:02d}/{str(y)[2:] if yy else y}"
def d_dash(y, m, d): return f"{d:02d}-{m:02d}-{y}"
def d_mon(y, m, d, sep=" "): return f"{d:02d}{sep}{MON[m-1]}{sep}{y}"

cases = []
def add(bank, note, header, rows, opening_line=None, newest_first=False, trailer=None, expected_skipped=0):
    lines = [f"{bank} - Statement of Account", "Account No: XXXXXXXX1234   Period: 01/12/2026 to 31/12/2026", header]
    body = rows[::-1] if newest_first else rows
    if opening_line and not newest_first: lines.append(opening_line)
    lines += body
    if trailer: lines += trailer
    exp = [{"date": f"{t[0]}-{t[1]:02d}-{t[2]:02d}", "amountPaise": round(t[4]*100), "direction": "DEBIT" if t[3]=="DR" else "CREDIT", "descContains": "MG ROAD" if t[5] == "ATM" else t[5]} for t in TX]
    if newest_first: exp = exp[::-1]
    if expected_skipped:
        # newest-first without opening balance: the oldest row (last printed) cannot be resolved
        exp = exp[:-1]
    cases.append({"bank": bank, "note": note, "text": "\n".join(lines), "expected": exp, "skipped": expected_skipped})

B = balances()
def cells(*xs): return "  ".join(x for x in xs if x is not None)

# SBI: Txn Date | Value Date | Description | Ref No./Cheque No. | Debit | Credit | Balance ; "1 Dec 2026"
rows = []
for t, b in zip(TX, B):
    y, m, d, k, a, kw = t
    desc = ("TO TRANSFER-" if k == "DR" else "BY TRANSFER-") + NARR[kw][0]
    rows.append(cells(f"{d} {MON[m-1]} {y}", f"{d} {MON[m-1]} {y}", desc, "TRANSFER TO 4897691162091" if k=="DR" else "TRANSFER FROM 9876543210", inr(a), inr(b)))
add("State Bank of India", "SBI: Txn Date, Value Date, Description, Ref No./Cheque No., Debit, Credit, Balance; dates like '1 Dec 2026'",
    cells("Txn Date","Value Date","Description","Ref No./Cheque No.","Debit","Credit","Balance"), rows, opening_line=cells("Balance as on 1 Dec 2026", inr(OPEN)) .replace("Balance as on", "Opening Balance as on"))

# HDFC: Date | Narration | Chq./Ref.No. | Value Dt | Withdrawal Amt. | Deposit Amt. | Closing Balance ; dd/mm/yy ; summary at end
rows = []
for t, b in zip(TX, B):
    y, m, d, k, a, kw = t
    rows.append(cells(d_slash(y,m,d,True), NARR[kw][1], "0000436512345000", d_slash(y,m,d,True), inr(a), inr(b)))
add("HDFC Bank", "HDFC: Date, Narration, Chq./Ref.No., Value Dt, Withdrawal Amt., Deposit Amt., Closing Balance; dd/mm/yy; STATEMENT SUMMARY at the end",
    cells("Date","Narration","Chq./Ref.No.","Value Dt","Withdrawal Amt.","Deposit Amt.","Closing Balance"), rows,
    opening_line=None,
    trailer=["STATEMENT SUMMARY :-", cells("Opening Balance","Dr Count","Cr Count","Debits","Credits","Closing Bal"), cells(inr(OPEN), "3", "1", inr(6749), inr(85000), inr(B[-1]))],
    expected_skipped=0)
cases[-1]["note"] += " (the opening balance is only in the summary, on the line under its heading)"

# ICICI: S No. | Value Date | Transaction Date | Cheque Number | Transaction Remarks | Withdrawal | Deposit | Balance
rows = []
for i, (t, b) in enumerate(zip(TX, B), 1):
    y, m, d, k, a, kw = t
    rows.append(cells(str(i), d_slash(y,m,d), d_slash(y,m,d), "-", NARR[kw][0], inr(a) if k=="DR" else "0.00", inr(a) if k=="CR" else "0.00", inr(b)))
add("ICICI Bank", "ICICI: S No., Value Date, Transaction Date, Cheque Number, Transaction Remarks, Withdrawal Amount (INR), Deposit Amount (INR), Balance (INR); 0.00 in the empty column",
    cells("S No.","Value Date","Transaction Date","Cheque Number","Transaction Remarks","Withdrawal Amount (INR )","Deposit Amount (INR )","Balance (INR )"), rows,
    opening_line=cells("Opening Balance", inr(OPEN)))

# Axis: Tran Date | Chq No | Particulars | Debit | Credit | Balance | Init. Br ; dd-mm-yyyy
rows = []
for t, b in zip(TX, B):
    y, m, d, k, a, kw = t
    rows.append(cells(d_dash(y,m,d), "", NARR[kw][0], inr(a), inr(b), "053"))
add("Axis Bank", "Axis: Tran Date, Chq No, Particulars, Debit, Credit, Balance, Init. Br; dd-mm-yyyy; branch code after the balance",
    cells("Tran Date","Chq No","Particulars","Debit","Credit","Balance","Init.","Br"), rows, opening_line=cells("OPENING BALANCE", inr(OPEN)))

# Kotak (new): DATE | TRANSACTION DETAILS | CHEQUE/REFERENCE# | DEBIT | CREDIT | BALANCE ; '01 Dec 2026'; newest first
rows = []
for t, b in zip(TX, B):
    y, m, d, k, a, kw = t
    rows.append(cells(d_mon(y,m,d), NARR[kw][0], "UPI-436512345000", inr(a), inr(b)))
add("Kotak Mahindra Bank", "Kotak: DATE, TRANSACTION DETAILS, CHEQUE/REFERENCE#, DEBIT, CREDIT, BALANCE; '01 Dec 2026'; newest first",
    cells("#","DATE","TRANSACTION DETAILS","CHEQUE/REFERENCE#","DEBIT","CREDIT","BALANCE"), rows, newest_first=True, expected_skipped=1)

# Kotak (older): Date | Narration | Chq/Ref No. | Withdrawal (Dr) | Deposit (Cr) | Balance  with (Dr)/(Cr) markers on amounts and balance
rows = []
for t, b in zip(TX, B):
    y, m, d, k, a, kw = t
    rows.append(cells(d_dash(y,m,d), NARR[kw][0], "436512345000", inr(a) + ("(Dr)" if k=="DR" else "(Cr)"), inr(b) + "(Cr)"))
add("Kotak Mahindra Bank (older)", "Kotak older: Date, Narration, Chq/Ref No., Withdrawal (Dr), Deposit (Cr), Balance; amounts carry (Dr)/(Cr)",
    cells("Date","Narration","Chq/Ref No.","Withdrawal (Dr)","Deposit (Cr)","Balance"), rows)

# PNB: Txn No. | Txn Date | Description | Branch Name | Cheque No. | Dr Amount | Cr Amount | Balance  'Cr' after balance
rows = []
for i, (t, b) in enumerate(zip(TX, B)):
    y, m, d, k, a, kw = t
    rows.append(cells(f"S{83145670+i}", d_slash(y,m,d), NARR[kw][0], "NEW DELHI", "", inr(a), inr(b) + " Cr"))
add("Punjab National Bank", "PNB: Txn No., Txn Date, Description, Branch Name, Cheque No., Dr Amount, Cr Amount, Balance with 'Cr'; alphanumeric txn no before the date",
    cells("Txn No.","Txn Date","Description","Branch Name","Cheque No.","Dr Amount","Cr Amount","Balance"), rows, opening_line=cells("Opening Balance", inr(OPEN) + " Cr"))

# Bank of Baroda: DATE | NARRATION | CHQ.NO. | WITHDRAWAL(DR) | DEPOSIT(CR) | BALANCE(INR)  '…Cr'
rows = []
for t, b in zip(TX, B):
    y, m, d, k, a, kw = t
    rows.append(cells(d_dash(y,m,d), NARR[kw][0], "", inr(a), inr(b) + "Cr"))
add("Bank of Baroda", "BoB: DATE, NARRATION, CHQ.NO., WITHDRAWAL(DR), DEPOSIT(CR), BALANCE(INR) with 'Cr' glued on",
    cells("DATE","NARRATION","CHQ.NO.","WITHDRAWAL(DR)","DEPOSIT(CR)","BALANCE(INR)"), rows, opening_line=cells("Opening Balance", inr(OPEN) + "Cr"))

# Canara: Txn Date (with time) | Value Date | Cheque No. | Description | Branch Code | Debit | Credit | Balance
rows = []
for t, b in zip(TX, B):
    y, m, d, k, a, kw = t
    rows.append(cells(d_dash(y,m,d), "10:15:32", d_dash(y,m,d), "", NARR[kw][0], "2345", inr(a), inr(b)))
add("Canara Bank", "Canara: Txn Date with time, Value Date, Cheque No., Description, Branch Code, Debit, Credit, Balance",
    cells("Txn Date","Value Date","Cheque No.","Description","Branch Code","Debit","Credit","Balance"), rows, opening_line=cells("Opening Balance", inr(OPEN)))

# Union Bank: Date | Tran Id | Remarks | Amount(Rs.) | Balance(Rs.)  with (Dr)/(Cr)
rows = []
for i, (t, b) in enumerate(zip(TX, B)):
    y, m, d, k, a, kw = t
    rows.append(cells(d_slash(y,m,d), f"S{4512340+i}", NARR[kw][0], inr(a) + (" (Dr)" if k=="DR" else " (Cr)"), inr(b) + " (Cr)"))
add("Union Bank of India", "Union: Date, Tran Id, Remarks, Amount(Rs.) with (Dr)/(Cr), Balance(Rs.)",
    cells("Date","Tran Id","Remarks","Amount(Rs.)","Balance(Rs.)"), rows)

# IDFC FIRST: Transaction Date | Value Date | Particulars | Cheque No | Debit | Credit | Balance ; '01-Dec-2026'
rows = []
for t, b in zip(TX, B):
    y, m, d, k, a, kw = t
    rows.append(cells(d_mon(y,m,d,"-"), d_mon(y,m,d,"-"), NARR[kw][0], "", inr(a), inr(b)))
add("IDFC FIRST Bank", "IDFC FIRST: Transaction Date, Value Date, Particulars, Cheque No, Debit, Credit, Balance; '01-Dec-2026'",
    cells("Transaction Date","Value Date","Particulars","Cheque No","Debit","Credit","Balance"), rows, opening_line=cells("Opening Balance", inr(OPEN)))

# Yes Bank: Transaction Date | Value Date | Cheque No/Reference No | Description | Withdrawals | Deposits | Running Balance
rows = []
for t, b in zip(TX, B):
    y, m, d, k, a, kw = t
    rows.append(cells(d_slash(y,m,d), d_slash(y,m,d), "436512345000", NARR[kw][0], inr(a), inr(b)))
add("Yes Bank", "Yes Bank: Transaction Date, Value Date, Cheque No/Reference No, Description, Withdrawals, Deposits, Running Balance",
    cells("Transaction Date","Value Date","Cheque No/Reference No","Description","Withdrawals","Deposits","Running Balance"), rows, opening_line=cells("Opening Balance", inr(OPEN)))

# IndusInd: Date | Particulars | Chq./Ref. No | Withdrawal | Deposit | Balance ; '01 Dec 2026'
rows = []
for t, b in zip(TX, B):
    y, m, d, k, a, kw = t
    rows.append(cells(d_mon(y,m,d), NARR[kw][0], "", inr(a), inr(b)))
add("IndusInd Bank", "IndusInd: Date, Particulars, Chq./Ref. No, Withdrawal, Deposit, Balance; '01 Dec 2026'",
    cells("Date","Particulars","Chq./Ref. No","Withdrawal","Deposit","Balance"), rows, opening_line=cells("Opening Balance", inr(OPEN)))

out = {"_about": "Synthetic statements in the layout of each popular Indian bank's PDF (column order, date style, Dr/Cr markers, row order), as text extraction yields them: one row per line, cells separated by two spaces. Same 4 transactions everywhere; opening balance 50,000.00. Layouts were taken from published sample statements; no real customer data. Generated by a script; edit the script, not this file, where possible.",
       "cases": cases}
json.dump(out, open(sys.argv[1], "w"), indent=1, ensure_ascii=False)
print(len(cases), "cases")
