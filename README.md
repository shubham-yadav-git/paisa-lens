<p align="center"><img src="docs/icon-512.png" width="112" alt="Paisa Lens logo"></p>
<h1 align="center">Paisa Lens</h1>
<p align="center"><b>Your money patterns. Your phone only.</b></p>
<p align="center">
<img src="https://img.shields.io/badge/internet%20permission-none-0F5E5C" alt="No internet permission">
<img src="https://img.shields.io/badge/ads-none-0F5E5C" alt="No ads">
<img src="https://img.shields.io/badge/tracking-none-0F5E5C" alt="No tracking">
<img src="https://img.shields.io/badge/license-MIT-3DDC97" alt="MIT">
</p>

Paisa Lens is an Android app that shows where your money goes. It reads bank SMS alerts, UPI app payment notifications (PhonePe, Google Pay, Paytm, CRED, BHIM…), statements you import and order emails you share. Everything is processed and stored **on your phone**.

## Get it
- **Android:** Google Play (in review).
- **iPhone:** free, without the App Store. Sideload it with SideStore or Sideloadly, see **[Install on iPhone](ios/INSTALL.md)**. SideStore source: `https://github.com/shubham-yadav-git/paisa-lens/releases/latest/download/apps.json`

## Privacy, enforced, not promised
- **No `INTERNET` permission.** The manifest strips every network permission (`tools:node="remove"`), and CI fails the build if one ever appears in the APK. The app cannot upload anything.
- **Only what it needs.** SMS from personal numbers are skipped before their text is read. OTPs and promotions are dropped. Notifications from apps other than the listed payment apps are ignored.
- **Encrypted at rest.** SQLCipher database with a random key wrapped by the Android Keystore. Excluded from cloud backup and device transfer.
- **No SDKs that phone home.** No ads, analytics or crash reporting.
- **Your files.** PDF reports and passphrase-encrypted backups go only where you save them.

## What it does
- Builds one transaction from many sightings. A UPI payment usually appears as a bank SMS, an app notification and a statement row. They are matched by UPI reference number (UTR/RRN), or by amount, time, account and merchant similarity, so each payment is counted once.
- Handles the awkward cases: transfers between your own accounts, reversals, refunds, failed payments, credit-card bill payments, wallet top-ups and carrier redelivery. Two genuine ₹20 chai payments a minute apart stay two payments.
- Uncertain matches are asked, never guessed. Every merge can be undone.
- Dashboard: monthly spend, categories, top merchants, 6-month trend, UPI vs card.
- Insights: subscriptions and regular payments, category spikes, weekday and time-of-day patterns.
- Budgets with on-device alerts, category rules you can teach, CSV statement import, order linking.

## Build
```bash
./gradlew :app:testDebugUnitTest   # parser + matcher tests
./gradlew :app:assembleDebug
```
Release builds are signed in CI (`.github/workflows/deploy-playstore.yml`, run manually). See `docs/DEPLOY.md`.

## Project layout
- `core/`: pure Kotlin: SMS / notification / CSV / order parsers, the duplicate `Matcher`, `Categorizer` and `Insights`. Fully unit-tested on synthetic samples.
- `data/`: Room + SQLCipher, the `Repository` that applies matcher decisions, backup and the PDF report.
- `ingest/`: SMS receiver and inbox scanner, payment notification listener, budget alerts.
- `ui/`: Jetpack Compose screens.

[Privacy policy](https://shubham-yadav-git.github.io/paisa-lens/privacy.html) · Issues and bank-format reports are welcome (please redact personal details).
