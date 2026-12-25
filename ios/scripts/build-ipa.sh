#!/usr/bin/env bash
# Builds an UNSIGNED PaisaLens.ipa for sideloading (SideStore / AltStore / Sideloadly).
# The sideloading tool signs it on the user's phone with their own free Apple ID.
# Usage: ios/scripts/build-ipa.sh [output-dir]   (default: ios/build/ipa)
set -euo pipefail
cd "$(dirname "$0")/.."
OUT="${1:-build/ipa}"
DD=build/ipa-derived
rm -rf "$DD" "$OUT/Payload"
mkdir -p "$OUT"
xcodebuild -project PaisaLens.xcodeproj -scheme PaisaLens -configuration Release \
  -destination 'generic/platform=iOS' -derivedDataPath "$DD" \
  CODE_SIGNING_ALLOWED=NO CODE_SIGNING_REQUIRED=NO CODE_SIGN_IDENTITY="" \
  build | grep -E "error:|BUILD (SUCCEEDED|FAILED)" || true
APP="$DD/Build/Products/Release-iphoneos/PaisaLens.app"
[ -d "$APP" ] || { echo "Build failed: $APP missing" >&2; exit 1; }
mkdir -p "$OUT/Payload"
cp -R "$APP" "$OUT/Payload/"
(cd "$OUT" && rm -f PaisaLens.ipa && zip -qry PaisaLens.ipa Payload && rm -rf Payload)
echo "→ $(cd "$OUT" && pwd)/PaisaLens.ipa ($(du -h "$OUT/PaisaLens.ipa" | cut -f1))"
