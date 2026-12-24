# Releasing to Google Play

Releases are built and signed by GitHub Actions (`Deploy to Google Play`, run manually from the Actions tab).

## One-time setup (owner)
1. **Upload keystore**, created and kept by the owner (never committed):
   `keytool -genkeypair -v -keystore paisalens-upload.jks -alias paisalens -keyalg RSA -keysize 4096 -validity 10000`
2. Repository secrets (Settings → Secrets → Actions, in environment `play-store`):
   - `KEYSTORE_BASE64`: `base64 -i paisalens-upload.jks | pbcopy`
   - `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`
   - `PLAY_STORE_SERVICE_ACCOUNT_JSON`: base64 of a Google Cloud service-account JSON key that has *Release manager* access to this app in Play Console.
3. The first bundle of a new app must be uploaded once by hand in Play Console (Internal testing → Create release). Download it from the workflow's artifact after running it with `status: draft`.

## Every release
Actions → Deploy to Google Play → Run workflow → choose the track (`internal` → `alpha` closed testing → `production`).
