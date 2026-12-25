package com.shubhamy.paisalens

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import androidx.room.Room
import com.shubhamy.paisalens.core.*
import com.shubhamy.paisalens.data.AppDatabase
import com.shubhamy.paisalens.data.StatementImportEntity
import com.shubhamy.paisalens.ingest.SmsScanner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * DEBUG builds only. Swaps in an in-memory database filled with synthetic SMS (through the
 * real parsers and matcher), then opens the app. Nothing is written to the real database or
 * prefs. Start it from a cold process (`am start -S`), see src/debug/AndroidManifest.xml.
 */
class DemoActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as PaisaLensApp
        if (!app.demoMode) {
            app.useDemoDatabase(Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build())
            DemoData.intentAccounts = intent.getStringExtra("PLAccounts") != "off"
            // `-e PLAi fake`: a stand-in for Gemini Nano (debug screenshots on devices without AICore). Never in release builds.
            if (intent.getStringExtra("PLAi") == "fake") app.aiReader = DemoAiReader
            DemoData.reconcileDemo = intent.getStringExtra("PLOpen").orEmpty().let { it.startsWith("reconcile") || it == "accounts" || it == "balances" }
            // `-e PLDuplicates on`: pairs for the review cards and for "Check for duplicates".
            val open = intent.getStringExtra("PLOpen").orEmpty()
            val duplicates = intent.getStringExtra("PLDuplicates") == "on" || open == "dup:found"
            // `-e PLOpen why:merged|why:transfer|why:bill|dup:found|dup:none`: a transaction's "Why this?" / duplicate check.
            val explain = open.startsWith("why:") || open.startsWith("dup:")
            runBlocking(Dispatchers.IO) { DemoData.seed(app); if (duplicates) DemoData.seedDuplicates(app); if (explain) DemoData.seedExplain(app) }
        }
        startActivity(Intent(this, MainActivity::class.java).putExtras(intent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        finish()
    }
}

object DemoData {
    /** `-e PLAccounts off`: no saved account edits (auto-detected accounts only). */
    var intentAccounts = true
    /** `-e PLOpen reconcile:<last4>` (and accounts / balances): two imported statements for last month, SBI ••9876 clean and ICICI ••2468 with problems. */
    var reconcileDemo = false

    suspend fun seed(app: PaisaLensApp) {
        val zone = ZoneId.systemDefault()
        val now = LocalDateTime.now()
        var refN = 436_512_340_000L
        fun ref(): String { refN += 7; return refN.toString() }
        fun at(daysAgo: Int, hour: Int, minute: Int = 10): Long =
            now.toLocalDate().minusDays(daysAgo.toLong()).atTime(hour, minute).atZone(zone).toInstant().toEpochMilli()
        suspend fun sms(sender: String, body: String, ts: Long) { SmsScanner.handle(app, sender, body, ts) }
        suspend fun upi(amount: String, who: String, daysAgo: Int, hour: Int) =
            sms("AD-HDFCBK", "Sent Rs.$amount From HDFC Bank A/C *1234 To $who On 24/12/26 Ref ${ref()} Not You? Call 18002586161", at(daysAgo, hour))
        val dueFmt = DateTimeFormatter.ofPattern("dd-MMM-yy", Locale.ENGLISH)
        val today = LocalDate.now()

        // Six months of history so trends, spikes and subscriptions show up.
        for (m in 0 until 6) {
            val base = m * 30
            sms("VM-HDFCBK", "Rs.85,000.00 credited to A/c XX1234 by NEFT from ACME PVT LTD on 01-12-26", at(base + 1, 10))
            upi("18000.00", "NOBROKER RENT", base + 2, 9)
            // Netflix went up from 499 to 649 with the last payment.
            sms("AD-AXISBK", "INR ${if (m == 0) "649.00" else "499.00"} debited A/c no. XX3456 UPI/P2M/${ref()}/NETFLIX Not you? SMS BLOCKUPI", at(base + 25, 7))
            upi("1499.00", "AIRTEL", base + 20, 20)
            upi("119.00", "SPOTIFY", base + 28, 8)
            upi("2200.00", "BESCOM", base + 12, 18)
            for (k in 0 until (if (m == 0) 7 else 4)) {
                upi("${280 + (k * 37 + m * 13) % 240}.00", if (k % 2 == 0) "SWIGGY" else "ZOMATO", base + 1 + k * 4, if (k % 3 == 0) 23 else 21)
            }
            upi("${900 + m * 40}.00", "ZEPTO", base + 5, 11)
            upi("${1200 + (m % 3) * 300}.00", "BLINKIT", base + 13, 19)
            upi("${350 + m * 20}.00", "UBER INDIA", base + 7, 9)
        }

        // Bank balances (three banks) and a meal card.
        sms("VM-HDFCBK", "Rs.3,500.00 debited from A/c XX1234 on 24-12-26 to VPA dmart@ybl (UPI Ref No 436512349999). Avl Bal Rs.1,12,450.75", at(1, 19))
        sms("AD-SBIINB", "Rs.2000 withdrawn from A/c XX9876 at SBI ATM S1AW000123 on 24Dec26. Avl Bal Rs.38,200", at(3, 18))
        sms("AD-AXISBK", "INR 899.00 debited A/c no. XX3456 UPI/P2M/${ref()}/MYNTRA Avl Bal INR 23,105.20 Not you? SMS BLOCKUPI", at(6, 13))
        sms("VM-PLUXEE", "Rs. 240.00 spent from Pluxee Meal wallet, card ending 7777 at CAFE COFFEE DAY on 22-12-2026 13:05. Avl bal Rs. 1,960.00", at(2, 13))

        // HDFC credit card 5678: statement, then paid in full from the card's own SMS.
        sms("AD-HDFCBK", "HDFC Bank Credit Card XX5678 Statement: Total Due Rs.18,240.50, Min Due Rs.920.00, Due Date ${today.plusDays(6).format(DateTimeFormatter.ofPattern("dd/MM/yyyy"))}. Pay via NetBanking/UPI to avoid charges.", at(14, 9))
        // Paid from the HDFC savings account (the bank's debit SMS), then the card's own "payment received".
        sms("AD-HDFCBK", "Sent Rs.18240.50 From HDFC Bank A/C *1234 To HDFC CC XX5678 On 21/12/26 Ref ${ref()}", at(4, 9))
        sms("AD-HDFCBK", "Payment of Rs.18,240.50 has been received towards your HDFC Bank Credit Card XX5678. Thank you.", at(4, 11))
        sms("AD-HDFCBK", "Good news! Your HDFC Bank Credit Card XX5678 limit has been increased to Rs.3,00,000.", at(40, 12))
        for ((i, shop) in listOf("AMAZON", "BIGBASKET", "INDIGO").withIndex()) {
            sms("BZ-HDFCBK", "Spent Rs.${2499 + i * 1750} On HDFC Bank Card 5678 At $shop On 2026-12-24:10:15:00 Bal Rs.${2_60_000 - i * 9_000}", at(10 - i * 3, 15))
        }
        sms("AD-HDFCBK", "HDFC Bank Credit Card XX5678: Avl Limit Rs.2,41,200.00 as of today.", at(2, 9))

        // ICICI credit card 4002: statement due in two days, not paid yet.
        sms("AD-ICICIT", "Dear Customer, statement for ICICI Bank Credit Card XX4002 has been sent to your email. Total amount of Rs 23,456.00 or minimum amount of Rs 1,200.00 is due by ${today.plusDays(2).format(dueFmt).uppercase()}.", at(18, 10))
        sms("AD-ICICIT", "Your ICICI Bank Credit Card XX4002 limit has been increased to Rs.1,50,000.", at(60, 12))
        for ((i, shop) in listOf("IND*AMAZON", "SWIGGY", "PVR INOX").withIndex()) {
            sms("AD-ICICIT", "INR ${listOf("1,234.00", "642.00", "2,450.00")[i]} spent on ICICI Bank Card XX4002 on 20-Oct-26 at $shop. Avl Lmt: INR ${listOf("1,05,310.00", "1,04,668.00", "1,02,218.00")[i]}. To dispute, call 18002662/SMS BLOCK 4002 to 9215676766", at(9 - i * 3, 20))
        }

        // A refund and a self-transfer.
        sms("AD-SBIINB", "Refund of Rs.499 from AMAZON credited to A/c XX9876", at(2, 12))
        val r = ref()
        upiWithRef(app, r, at(5, 9))
        sms("AD-SBIINB", "Rs.10,000.00 credited to A/c XX9876 on 24-12-26 by IMPS UPI Ref $r", at(5, 9, 11))
        // A debit card on the HDFC account, and a family member's account whose SMS reach this phone.
        sms("VM-HDFCBK", "Rs.1250.00 spent on your HDFC Bank Debit Card XX9999 at DMART on 23-12-26. Avl bal Rs.1,11,200.75", at(1, 20))
        sms("AD-CANBNK", "Rs.4,500.00 debited from A/c XX4444 on 22-12-26 to VPA lic@ybl (UPI Ref No 436512348888). Avl Bal Rs.62,300.00", at(3, 10))
        if (intentAccounts) {
            app.repo.saveAccount(AccountSetting("acct:1234", "1234", "HDFC", AccountType.SAVINGS, "Salary account"))
            app.repo.saveAccount(AccountSetting("acct:9999", "9999", "HDFC", AccountType.DEBIT_CARD, null, linkedTo = "acct:1234"))
            app.repo.saveAccount(AccountSetting("acct:5678", "5678", "HDFC", AccountType.CREDIT_CARD, "Travel card"))
            app.repo.saveAccount(AccountSetting("acct:4444", "4444", "Canara", AccountType.SAVINGS, "Mom's account", mine = false))
            app.repo.addSelfId("A SHARMA", SelfIdKind.NAME)
        }
        app.repo.setBudget(null, 75_000_00)
        app.repo.setBudget(Category.FOOD, 6_000_00)
        if (reconcileDemo) seedReconcile(app)
        // Bank messages no template reads, for the Skipped messages screen.
        app.repo.addUnparsed("JM-KOTAKB", at(2, 11), "Your Kotak A/c x5521 has a txn of INR 1,180.00 at IRCTC on 23-12-2026. Not you? Call 18602662666")
        app.repo.addUnparsed("VK-IDFCFB", at(4, 16), "A/C XX7710: INR 2,500.00 trf to RAHUL S, IMPS ref 436512349911. Bal INR 41,220.10")
    }

    /** Statement rows the rules can't decide about, and split pairs "Check for duplicates" hasn't seen (as on iOS). */
    suspend fun seedDuplicates(app: PaisaLensApp) {
        val zone = ZoneId.systemDefault()
        fun at(daysAgo: Int, hour: Int) = LocalDate.now().minusDays(daysAgo.toLong()).atTime(hour, 12).atZone(zone).toInstant().toEpochMilli()
        suspend fun sms(who: String, amount: String, last4: String, ts: Long, tail: String = "") =
            SmsScanner.handle(app, "AD-HDFCBK", "Sent Rs.$amount From HDFC Bank A/C *$last4 To $who On 24/12/26$tail", ts)
        suspend fun row(narration: String, paise: Long, ts: Long, balance: Long? = null) {
            app.repo.ingest(StatementImporter.record("hdfc.csv", narration, paise, Direction.DEBIT, ts, null, "1234", balance, "24/12/2026  $narration  debit"))
        }
        sms("SHARMA STORES", "742.00", "1234", at(2, 19))
        row("UPI-SS RETAIL VENTURES-PAYMENT", 742_00, at(2, 12))
        sms("GUPTA DAIRY", "318.00", "1234", at(1, 8))
        row("POS CITY MART 77", 318_00, at(1, 12))
        // Card 7788 draws from account 1234; linked after both copies arrived, so only a re-check sees them.
        sms("BLUE TOKAI", "529.00", "7788", at(3, 10))
        row("UPI-BLUE TOKAI COFFEE-PAYMENT", 529_00, at(3, 12))
        // The same, with the balance on both sides: merged without asking.
        sms("THIRD WAVE", "264.00", "7788", at(4, 10), " Avl Bal Rs.40,000.00")
        row("UPI-THIRD WAVE ROASTERS-PAYMENT", 264_00, at(4, 12), 40_000_00)
        app.repo.saveAccount(AccountSetting("acct:7788", "7788", "HDFC", AccountType.DEBIT_CARD, null, linkedTo = "acct:1234"))
    }

    /** A payment seen by SMS and on a statement, and two payments the balance tells apart. */
    suspend fun seedExplain(app: PaisaLensApp) {
        val zone = ZoneId.systemDefault()
        fun at(daysAgo: Int, hour: Int) = LocalDate.now().minusDays(daysAgo.toLong()).atTime(hour, 10).atZone(zone).toInstant().toEpochMilli()
        SmsScanner.handle(app, "AD-HDFCBK", "Sent Rs.1849.00 From HDFC Bank A/C *1234 To SWIGGY On 24/12/26 Ref 436512347777", at(2, 21))
        app.repo.ingest(StatementImporter.record("HDFC_statement.csv", "UPI-BUNDL TECHNOLOGIES-436512347777", 1_849_00, Direction.DEBIT, at(2, 12),
            "436512347777", "1234", null, "24/12/2026  UPI-BUNDL TECHNOLOGIES-436512347777  1,849.00"))
        SmsScanner.handle(app, "AD-HDFCBK", "Sent Rs.388.00 From HDFC Bank A/C *1234 To CHAI POINT On 23/12/26 Avl Bal Rs.9,388.00", at(3, 10))
        SmsScanner.handle(app, "AD-HDFCBK", "Sent Rs.388.00 From HDFC Bank A/C *1234 To CHAI POINT On 24/12/26 Avl Bal Rs.9,000.00", at(2, 10))
    }

    private suspend fun seedReconcile(app: PaisaLensApp) {
        val zone = ZoneId.systemDefault()
        val month = Reconcile.Period.lastFullMonth(LocalDate.now())
        fun d(n: Int) = LocalDate.ofEpochDay(month.fromDay + n - 1)
        fun row(n: Int) = d(n).format(DateTimeFormatter.ofPattern("dd/MM/yyyy"))
        fun sms(n: Int) = d(n).format(DateTimeFormatter.ofPattern("dd-MM-yy"))
        fun at(n: Int, hour: Int) = d(n).atTime(hour, 5).atZone(zone).toInstant().toEpochMilli()
        suspend fun import(name: String, last4: String, csv: String) {
            val r = StatementImporter.import(name, csv, last4, zone)
            app.repo.ingestAll(r.records)
            StatementImportEntity.of(r, AccountSetting.keyOf(last4), name, System.currentTimeMillis())?.let { app.repo.addStatementImport(it) }
        }
        // SBI ••9876: every row adds up and nothing else happened on the account that month.
        import("SBI_statement.csv", "9876", "Date,Narration,Withdrawal,Deposit,Balance\n" +
            "${row(2)},UPI-DMART-436512347101,2000.00,,38000.00\n${row(14)},NEFT CR RAHUL K,,1500.00,39500.00\n${row(22)},ATM WDL S1AW000123,3000.00,,36500.00\n")
        // ICICI ••2468: alerts first, then a statement with an unreadable row, a payment it doesn't have, and a late posting.
        SmsScanner.handle(app, "AD-ICICIB", "Rs.1,200.00 debited from A/c XX2468 on ${sms(3)} to VPA zepto@ybl (UPI Ref No 436512348101). Avl Bal Rs.48,800.00", at(3, 10))
        SmsScanner.handle(app, "AD-ICICIB", "Rs.649.00 debited from A/c XX2468 on ${sms(8)} to VPA netflix@ybl (UPI Ref No 436512348102). Avl Bal Rs.48,151.00", at(8, 9))
        SmsScanner.handle(app, "AD-ICICIB", "Rs.4,500.00 debited from A/c XX2468 on ${sms(10)} to VPA lic@ybl (UPI Ref No 436512348103).", at(10, 18))
        SmsScanner.handle(app, "AD-ICICIB", "Rs.450.00 debited from A/c XX2468 on ${sms(17)} to VPA swiggy@ybl (UPI Ref No 436512348104).", at(17, 21))
        import("ICICI_Statement.csv", "2468", "Date,Narration,Withdrawal,Deposit,Balance\n" +
            "${row(3)},UPI-ZEPTO-436512348101,1200.00,,48800.00\n${row(8)},UPI-NETFLIX-436512348102,649.00,,48151.00\n" +
            "${row(12)},ATM CASH S1AW0042,1O00.00,,47151.00\n${row(20)},UPI-SWIGGY-436512348104,450.00,,46701.00\n")
    }

    private suspend fun upiWithRef(app: PaisaLensApp, ref: String, ts: Long) =
        SmsScanner.handle(app, "AD-HDFCBK", "Sent Rs.10000.00 From HDFC Bank A/C *1234 To MY SAVINGS On 24/12/26 Ref $ref", ts)
}

/** Debug-only stand-in for the on-device model: reads amount / account / merchant with simple rules, then goes through the real validation. */
object DemoAiReader : MessageReader {
    override suspend fun status() = AiStatus.AVAILABLE
    override suspend fun read(text: String, sender: String, timestamp: Long): AiCandidate? {
        val amount = Amounts.CURRENCY_AMOUNT.find(text)?.groupValues?.get(1) ?: return null
        val credit = Regex("""(?i)\b(credited|received)\b""").containsMatchIn(text)
        val merchant = Regex("""(?i)\b(?:at|to)\s+([A-Z][A-Z ]{2,20}?)(?:\s+on\b|,|\.)""").find(text)?.groupValues?.get(1)?.trim()
        val acct = Regex("""(?i)[x*]+(\d{4})""").find(text)?.groupValues?.get(1)
        return AiCandidate(true, amount, if (credit) "CREDIT" else "DEBIT", merchant, null, acct, "payment", 0.9)
    }

    override suspend fun summarize(lines: List<String>): String = "Here is how this payment is treated: " +
        lines.filter { it.startsWith("Counted") || it.startsWith("Not counted") || it.startsWith("Refund:") }.joinToString(" ") + "."

    /** Answers for the two seeded questions, as the iOS demo does. */
    override suspend fun compare(a: PairSide, b: PairSide): AiPairOpinion? = when {
        "SS RETAIL" in a.text + b.text -> AiPairOpinion("yes", "yes", 0.82, "merchant legal name")
        "CITY MART" in a.text + b.text -> AiPairOpinion("no", "no", 0.77, "different merchant")
        else -> null
    }
}
