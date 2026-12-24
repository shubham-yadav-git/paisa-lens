#!/usr/bin/env bash
# One-time release setup, run by the app owner on their own Mac:
#   1. creates the Play upload keystore (you choose the password; it never leaves this Mac except as GitHub secrets)
#   2. writes keystore.properties (git-ignored) so local release builds are signed
#   3. builds the signed release bundle (.aab) for the first manual upload to Play Console
#   4. stores the signing secrets in the GitHub repo for the CI deploy workflow
set -euo pipefail
cd "$(dirname "$0")/.."
KEYDIR="$HOME/AndroidStudioProjects/PaisaLens-keys"
KS="$KEYDIR/paisalens-upload.jks"
ALIAS=paisalens
export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"
mkdir -p "$KEYDIR"; chmod 700 "$KEYDIR"

if [ -f "$KS" ]; then
  echo "Keystore already exists at $KS. Enter its password."
  read -rsp "Keystore password: " PW; echo
else
  read -rsp "Choose a keystore password (min 8 chars): " PW; echo
  read -rsp "Repeat it: " PW2; echo
  [ "$PW" = "$PW2" ] || { echo "Passwords differ"; exit 1; }
  [ ${#PW} -ge 8 ] || { echo "Too short"; exit 1; }
  KSPW="$PW" "$JAVA_HOME/bin/keytool" -genkeypair -keystore "$KS" -alias "$ALIAS" -keyalg RSA -keysize 4096 -validity 10000 \
    -storepass:env KSPW -keypass:env KSPW -dname "CN=Paisa Lens, O=Paisa Lens, C=IN"
  chmod 600 "$KS"
  echo "Created $KS. BACK IT UP (e.g. a password manager). Without it you can't update the app (Play App Signing can reset an upload key, but slowly)."
fi

cat > keystore.properties <<PROPS
storeFile=$KS
storePassword=$PW
keyAlias=$ALIAS
keyPassword=$PW
PROPS
chmod 600 keystore.properties

./gradlew :app:bundleRelease
AAB=app/build/outputs/bundle/release/app-release.aab
cp "$AAB" "$HOME/Desktop/paisa-lens-1.0.0.aab"
echo "Signed bundle: $HOME/Desktop/paisa-lens-1.0.0.aab"

if command -v gh >/dev/null; then
  base64 -i "$KS" | gh secret set KEYSTORE_BASE64 --env play-store
  printf %s "$PW" | gh secret set KEYSTORE_PASSWORD --env play-store
  printf %s "$PW" | gh secret set KEY_PASSWORD --env play-store
  printf %s "$ALIAS" | gh secret set KEY_ALIAS --env play-store
  echo "GitHub secrets set (environment: play-store)."
fi
unset PW PW2
echo "Done."
