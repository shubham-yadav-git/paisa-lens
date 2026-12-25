# Paisa Lens for iPhone

The native SwiftUI version of Paisa Lens: a fully offline expense analyser. It uses the same parsers, duplicate matcher, categories and insights as the Android app, ported to Swift with the Android unit tests.

<p>
<img src="screenshots/01-onboarding-privacy.png" width="160">
<img src="screenshots/02-overview.png" width="160">
<img src="screenshots/03-transactions.png" width="160">
<img src="screenshots/04-insights.png" width="160">
<img src="screenshots/05-privacy.png" width="160">
<img src="screenshots/06-shortcuts-guide.png" width="160">
</p>

## Privacy on iOS
- **No networking code.** There's no URLSession, no analytics and no third-party packages. It uses only Apple frameworks: SwiftUI, Charts, SQLite3, CryptoKit, CommonCrypto, PDFKit, LocalAuthentication and AppIntents. You can check this in Settings → Privacy & Security → App Privacy Report.
- **iOS Data Protection.** The SQLite database is opened with `NSFileProtectionComplete`, so it can't be read while the phone is locked. Its folder is excluded from iCloud and computer backups (`isExcludedFromBackup`).
- **App lock.** Face ID or passcode (LocalAuthentication). The app locks again after 60 seconds in the background, and the app-switcher snapshot is covered.
- **Encrypted backups.** Backups go to Files only, encrypted with AES-256-GCM. The key is derived with PBKDF2-HMAC-SHA256 at 210,000 iterations. The file format (`PLB1`) and the JSON are the same as on Android, so a backup made on Android restores on iPhone and the other way round.
- **Free Apple ID only.** The app needs no entitlements: no App Groups, iCloud, push or associated domains.

## How transactions get in
iOS doesn't let any app read SMS or other apps' notifications. Paisa Lens uses four sources instead:

| Source | How |
|---|---|
| **Bank SMS via Shortcuts** (automatic) | You create a Shortcuts automation that runs Paisa Lens's **Log bank message** action whenever a matching SMS arrives. It runs on the iPhone. |
| **Bank & order emails via Shortcuts** (automatic) | An Email automation on your mail account runs **Log email** for each new email. Bank alerts and order confirmations (Amazon, Flipkart, Swiggy, Zomato and others) are kept; every other email is dropped in memory without being saved. Works with accounts in Apple's Mail app. |
| **Paste messages** | Copy one or many bank SMS in Messages, then go to Transactions → + → Paste messages. The date is read from each message, and pasting the same message twice only adds it once. |
| **Statements** | CSV or TSV files (columns found by header, same as Android) and PDF text (via PDFKit; password-protected PDFs are supported). Open them from Files, or use **Share → Paisa Lens** from any app. |
| **Manual / cash** | Transactions → + → Add cash / manual entry. |

Every source goes through the same matcher. It merges by reference number, scores fuzzy matches, links transfers and reversals, and drops raw-hash duplicates. So an SMS, a pasted copy and a statement row for the same payment count once.

### Setting up the Shortcuts automation
The app has a Connect screen (Transactions → + → Connect SMS & email) with one button per automation: it copies the keyword and opens Shortcuts, and each row turns green after its first message. iOS doesn't let apps create automations, so you save each one yourself, once. The Paisa Lens actions connect to *Shortcut Input* by themselves.

1. Open **Shortcuts** → **Automation** tab → **+** / **New Automation**.
2. Choose **Message**. Tap **Message Contains** and type `debited`. Leave Sender empty.
3. Pick **Run Immediately** (not "Run After Confirmation"). Optionally turn off **Notify When Run**. Tap **Next**.
4. **New Blank Automation** → **Add Action** → search **Paisa Lens** → **Log bank message**.
5. Tap the *Message* field and choose **Shortcut Input**. Optionally, under the arrow, set *Sender* to Shortcut Input → Sender. Messages from phone numbers are then ignored. Tap **Done**.
6. Repeat with `credited`, and add `spent` or `Rs` if your bank uses those words. "Message Contains" takes one phrase per automation, as far as we know. If one SMS triggers two automations, Paisa Lens still counts it once (this is covered by a unit test).

**Emails:** Automation → **+** → **Email** → **Account** → pick your mail account → **Run Immediately** → **Next** → search **Paisa Lens** → **Log email** → **Done**. Bank alert emails become a second source of the same payment as the SMS (merged by reference number or amount and time); order emails are linked to their payment.

To test it, run *Log bank message* by hand in Shortcuts with
`Sent Rs.1.00 From HDFC Bank A/C *1234 To TEST SHOP On 24/12/26 Ref 436512345678`.

What happens to a message:
- It's parsed in memory first. OTPs, promotions, payment requests and messages from phone numbers are dropped without being written anywhere.
- If the iPhone is locked, the message waits in a small `completeUnlessOpen` spool folder. That folder can be written while the phone is locked but not read. The message is added to the database when you next unlock and open the app.

## Install on your own iPhone, free (no paid developer account)
You need a Mac with Xcode, a free Apple ID and a USB cable.

1. Open `ios/PaisaLens.xcodeproj` in Xcode.
2. **Xcode → Settings → Accounts → +** and sign in with your Apple ID. This creates a **Personal Team**.
3. Select the **PaisaLens** target → **Signing & Capabilities**. Keep "Automatically manage signing" on, and choose your **(Personal Team)** under Team. If Xcode says the bundle id is unavailable, change `com.shubhamy.paisalens` to something unique, e.g. `com.yourname.paisalens`.
4. Plug in the iPhone, unlock it and tap **Trust This Computer**.
5. Turn on **Developer Mode** on the iPhone: Settings → Privacy & Security → Developer Mode → On. The phone restarts; confirm when it asks.
6. In Xcode, choose your iPhone as the run destination and press **Run (⌘R)**.
7. The first time, iOS blocks the app until you trust it. Go to Settings → General → **VPN & Device Management** → your Apple ID → **Trust**.

You can also use the script instead of steps 3 and 6:
```bash
cd ios
TEAM_ID=ABCDE12345 ./scripts/install-on-iphone.sh          # optional: BUNDLE_ID=com.yourname.paisalens
```
The script uses `xcodebuild -allowProvisioningUpdates` and `xcrun devicectl`.

### Limits of free signing
- **The app expires after 7 days.** To refresh, plug in the iPhone and press **Run** again, or rerun the script. Installing over the existing app keeps your data. **Don't delete the app to reinstall it: deleting it deletes your data.** Export an encrypted backup first if you're unsure.
- While the app is expired, the Shortcuts automation can't run it, so SMS from those days aren't captured. Afterwards, paste them in from Messages or import a statement for the gap. Duplicates are merged.
- A free account can have **3 sideloaded apps** on a device at a time, and 10 app ids per week.
- AltStore or SideStore can refresh the 7-day signature automatically from the phone if you'd rather not plug in every week.

## Build and test
```bash
cd ios
xcodebuild -scheme PaisaLens -destination 'platform=iOS Simulator,name=iPhone 17 Pro' build
xcodebuild -scheme PaisaLens -destination 'platform=iOS Simulator,name=iPhone 17 Pro' test
```
There are 72 XCTests:
- Every case from the Kotlin `SmsParserTest`, `OtherParsersTest` and `MatcherTest`.
- iOS-specific checks: CRLF CSV, 2-digit years, PDF text with a running balance, password-protected PDFs.
- Store tests: SQLite persistence, spool then drain, two automations for one SMS, re-paste, statement-to-SMS merge, reversal linking, review merge, backup round trip, wrong passphrase, an Android-format backup, a PBKDF2 test vector, and wipe.

For screenshots, a Debug build accepts `-PLDemo` (synthetic data, in memory only) plus `-PLTab overview|transactions|insights|privacy`, `-PLOnboarding` and `-PLGuide`.

## Layout
```
ios/
  PaisaLens.xcodeproj           hand-written project (synchronized folders) + shared scheme
  Config/Info.plist             Face ID text, document types (CSV/PDF/backup), .plb type
  PaisaLens/Core/               pure Swift ports: SmsParser, NotificationParser, OrderParser,
                                StatementImporter, PdfStatementParser, MessageText, Matcher,
                                Similarity, Categorizer, Insights, Amounts, models
  PaisaLens/Data/               SQLiteStore (file protection), Repository, Spool, Backup
  PaisaLens/Intents/            "Log bank message" and "Log email" App Intents + App Shortcuts
  PaisaLens/App/                app entry, AppModel (lock, imports), PDF text, demo data (Debug)
  PaisaLens/UI/                 Onboarding, Overview, Transactions, Insights, Privacy, sheets
  PaisaLens/Assets.xcassets     1024 px icon from branding/icon-512.png, brand colours
  PaisaLensTests/               XCTest
  scripts/install-on-iphone.sh  build + install to a connected iPhone
  screenshots/                  simulator screenshots
```

## Known limits
- Capture while the phone is locked (spool, then drain on unlock) is unit-tested, but not on a real device. The simulator doesn't enforce Data Protection.
- PDF statements have no columns once turned into text. A row whose direction can't be told from a Dr/Cr marker or the balance change is skipped and counted, not guessed. CSV is still the most reliable import.
- Budgets show progress in the app but send no notifications.
