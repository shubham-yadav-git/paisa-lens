#if DEBUG
import Foundation

/// Synthetic data for simulator screenshots (launch argument -PLDemo). Goes through the real parser
/// and matcher, kept in memory only. Never compiled into Release builds.
enum DemoData {
    @MainActor
    static func seed(_ repo: Repository) {
        let cal = Calendar.current
        let now = Date()
        var refN = 436_512_340_000
        func ref() -> String { refN += 7; return String(refN) }
        func at(_ daysAgo: Int, _ hour: Int, _ minute: Int = 10) -> Int64 {
            let d = cal.date(byAdding: .day, value: -daysAgo, to: now)!
            return Clock.ms(cal.date(bySettingHour: hour, minute: minute, second: 0, of: d)!)
        }
        func sms(_ sender: String, _ body: String, _ ts: Int64) {
            if let r = SmsParser.parse(sender: sender, body: body, timestamp: ts).record { repo.ingest(r) }
        }
        func upi(_ amount: String, _ who: String, _ daysAgo: Int, _ hour: Int) {
            sms("AD-HDFCBK", "Sent Rs.\(amount) From HDFC Bank A/C *1234 To \(who) On 24/12/26 Ref \(ref()) Not You? Call 18002586161", at(daysAgo, hour))
        }

        // Six months of history so trends, spikes and subscriptions show up.
        for m in 0..<6 {
            let base = m * 30
            sms("AD-AXISBK", "INR 649.00 debited A/c no. XX1234 UPI/P2M/\(ref())/NETFLIX Not you? SMS BLOCKUPI", at(base + 3, 7))
            sms("VM-HDFCBK", "Rs.85,000.00 credited to A/c XX1234 by NEFT from ACME PVT LTD on 01-12-26", at(base + 1, 10))
            upi("18000.00", "NOBROKER RENT", base + 2, 9)
            upi("1499.00", "AIRTEL", base + 6, 20)
            if base + 26 > 0 { upi("2200.00", "BESCOM", base + 12, 18) }
            for k in 0..<(m == 0 ? 7 : 4) {
                let d = base + 1 + k * 4
                upi(String(format: "%d.00", 280 + (k * 37 + m * 13) % 240), k % 2 == 0 ? "SWIGGY" : "ZOMATO", d, k % 3 == 0 ? 23 : 21)
            }
            upi(String(format: "%d.00", 900 + m * 40), "ZEPTO", base + 5, 11)
            upi(String(format: "%d.00", 1200 + (m % 3) * 300), "BLINKIT", base + 13, 19)
            sms("BZ-HDFCBK", "Spent Rs.\(2499 + m * 150) On HDFC Bank Card 5678 At AMAZON On 2026-12-24:10:15:00 Bal Rs.48,000", at(base + 9, 15))
            upi(String(format: "%d.00", 350 + m * 20), "UBER INDIA", base + 7, 9)
            upi("500.00", "Ramesh Kumar", base + 10, 13)
        }
        // This month: a spike in shopping, weekend outing, a refund, a self-transfer, card bill.
        sms("BZ-HDFCBK", "Spent Rs.12,999 On HDFC Bank Card 5678 At FLIPKART On 2026-12-24:10:15:00 Bal Rs.35,000", at(4, 14))
        sms("AD-SBICRD", "Refund of Rs.499 from AMAZON credited to your SBI Credit Card ending 5678", at(2, 12))
        upi("2450.00", "PVR INOX", 3, 19)
        let r = ref()
        sms("AD-HDFCBK", "Sent Rs.10000.00 From HDFC Bank A/C *1234 To SHUBHAM SAVINGS On 24/12/26 Ref \(r)", at(5, 9))
        sms("AD-SBIINB", "Rs.10,000.00 credited to A/c XX9876 on 24-12-26 by IMPS UPI Ref \(r)", at(5, 9, 11))
        sms("AD-HDFCBK", "Sent Rs.15000.00 From HDFC Bank A/C *1234 To CRED Club On 24/12/26 Ref \(ref())", at(6, 21))
        sms("AD-SBIINB", "Rs.2000 withdrawn from A/c XX1234 at SBI ATM S1AW000123 on 24Dec26. Avl Bal Rs.8000", at(1, 18))
        // A pasted message and a statement row that needs confirming (same day, no name).
        let csv = "Date,Narration,Withdrawal Amt.,Deposit Amt.\n\(dmy(at(8, 12))),ECOM PUR 9876 ONLINE,899.00,\n"
        if let row = StatementImporter.import(fileName: "hdfc.csv", content: csv, accountLast4: "1234").records.first {
            sms("BZ-HDFCBK", "Spent Rs.899 On HDFC Bank Card 1234 At MYNTRA On 2026-12-24:10:15:00", at(8, 16))
            repo.ingest(row)
        }
        repo.addManual(amountPaise: 6000, direction: .DEBIT, who: "Chai stall", timestamp: at(0, 8), category: .FOOD)
        repo.addUnparsed(sender: "AD-YESBNK", timestamp: at(2, 10), body: "Your a/c XX4321 has a txn of INR 1,250 at MERCHANT 8812 (unrecognised format sample)")
        repo.setBudget(nil, 75_000_00)
        repo.setBudget(.FOOD, 6_000_00)
        repo.setBudget(.SHOPPING, 10_000_00)
    }

    private static func dmy(_ ms: Int64) -> String {
        let f = DateFormatter(); f.dateFormat = "dd/MM/yyyy"; return f.string(from: Clock.date(ms))
    }
}
#endif
