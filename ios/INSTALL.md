# Install Paisa Lens on iPhone (free, no App Store)

Paisa Lens isn't on the App Store, because listing an app there costs $99 a year. Instead you sideload it: your own free Apple ID signs the app on your phone. It's the same app and the same privacy, with no internet, no account and no ads.

**You need:** an iPhone on iOS 17 or later, a free Apple ID, and a Mac or Windows PC for the first setup.

## Option A: SideStore (recommended, refreshes itself)

SideStore installs once with a computer. After that it re-signs Paisa Lens on the phone over Wi-Fi, and updates show up inside it.

1. **Install SideStore** by following the official guide at <https://docs.sidestore.io>. It takes about 15 minutes and needs the computer only this once.
2. **Turn on Developer Mode** on the iPhone: Settings → Privacy & Security → Developer Mode → On → Restart.
3. **Add the Paisa Lens source:** in SideStore go to **Sources** → **+** and paste:
   ```
   https://github.com/shubham-yadav-git/paisa-lens/releases/latest/download/apps.json
   ```
4. Open **Browse** → **Paisa Lens** → **Free** to install it.
5. **Keep it running:** open SideStore about once a week and tap **Refresh All**. Free Apple ID apps expire after 7 days. Your data stays when you refresh.

## Option B: Sideloadly (simpler, needs the computer every week)

1. Install Sideloadly (<https://sideloadly.io>) on your Mac or PC.
2. Download **PaisaLens.ipa** from the [latest release](https://github.com/shubham-yadav-git/paisa-lens/releases/latest).
3. Plug in the iPhone, drag the `.ipa` into Sideloadly, enter your Apple ID and click **Start**.
4. On the iPhone, go to Settings → General → **VPN & Device Management** → your Apple ID → **Trust**.
5. Turn on Developer Mode (Settings → Privacy & Security), if asked.
6. Repeat step 3 within 7 days to keep the app working. Your data stays.

## Option C: Build it yourself with Xcode (Mac)

Clone this repo and run `TEAM_ID=<your team> ios/scripts/install-on-iphone.sh` (see [ios/README.md](README.md)).

## Good to know
- **Don't delete the app to "fix" an expired install.** Deleting it erases your data. Just refresh or reinstall over it. Make a backup now and then (Privacy → Backup).
- A free Apple ID can have **3 sideloaded apps** at a time, SideStore included.
- **Nothing is sent anywhere.** Your Apple ID is used only by SideStore, Sideloadly or Xcode, to sign the app with Apple. Paisa Lens itself has no internet access.
- After installing, open **Transactions → + → Connect SMS & email** to set up the Shortcuts automations.
