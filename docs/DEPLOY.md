# Releasing to Google Play

Releases are built and signed by GitHub Actions (`Deploy to Google Play`). Same flow as WallApp:

- **Pull request**: unit tests, lint and a debug APK (`CI`).
- **Push to main** that touches the Android app: signed bundle and APK, uploaded to the **internal** track.
- **Run workflow** by hand: any other track, and optionally a GitHub Release.

Run from another branch, or from a fork with its own keystore, the workflow still builds and keeps the signed files as an artifact, but uploads nothing to Play.

## One-time setup (owner)
1. **Upload keystore**, created and kept by the owner (never committed):
   `keytool -genkeypair -v -keystore paisalens-upload.jks -alias paisalens -keyalg RSA -keysize 4096 -validity 10000`
2. Repository secrets (Settings → Secrets → Actions, in environment `play-store`):
   - `KEYSTORE_BASE64`: `base64 -i paisalens-upload.jks | pbcopy`
   - `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`
3. **Google Play access**, without a key: GitHub signs in to Google Cloud through Workload Identity Federation.
   - Service account `paisalens-deployer` (project `wallapp-611ae`), invited in Play Console → Users and permissions for this app only.
   - Workload identity pool `github`, provider `paisa-lens`: issuer `https://token.actions.githubusercontent.com`, mapping `google.subject=assertion.sub`, `attribute.repository_id=assertion.repository_id`, condition `assertion.repository_id == '1510622744' && assertion.ref == 'refs/heads/main'`.
   - The pool's `attribute.repository_id/1510622744` has *Workload Identity User* on the service account.
4. The first bundle of a new app must be uploaded once by hand in Play Console (Internal testing → Create release). Download it from the workflow's artifact after running it with `status: draft`.


## Every release
1. Update `distribution/whatsnew/`.
2. Merge to main: the build goes to internal testing. Versions come from the workflow's run number: code 100 + run, name 1.7.run. Local uploads (up to 1.6.2, code 9) can't follow a CI upload unless their code is higher.
3. Actions → Deploy to Google Play → Run workflow → choose the track (`alpha` closed testing → `production`).

Play re-signs the app with its own key, so an APK from GitHub and an install from Play can't update each other.
