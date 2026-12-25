#!/usr/bin/env bash
# Build Paisa Lens and install it on a USB-connected iPhone using a FREE Apple ID (Personal Team).
#
# One-time setup (see ../README.md): Xcode → Settings → Accounts → add your Apple ID, plug in the
# iPhone, trust the Mac, and turn on Developer Mode on the iPhone.
#
# Usage:
#   TEAM_ID=ABCDE12345 ./scripts/install-on-iphone.sh
#   TEAM_ID=ABCDE12345 BUNDLE_ID=com.yourname.paisalens ./scripts/install-on-iphone.sh   # if the id is taken
#   DEVICE=<udid or name> ...                                                           # if several devices
#
# Find TEAM_ID: Xcode → Settings → Accounts → your Apple ID → "Personal Team" (10 characters), or
# in the Signing & Capabilities tab after picking the team once.
set -euo pipefail

cd "$(dirname "$0")/.."
TEAM_ID="${TEAM_ID:-}"
BUNDLE_ID="${BUNDLE_ID:-com.shubhamy.paisalens}"
BUILD_DIR="${BUILD_DIR:-$PWD/build/device}"

if [[ -z "$TEAM_ID" ]]; then
  echo "Set TEAM_ID to your Personal Team id, e.g. TEAM_ID=ABCDE12345 $0" >&2
  echo "Xcode → Settings → Accounts → (your Apple ID) shows it." >&2
  exit 1
fi

# Pick the connected iPhone.
if [[ -z "${DEVICE:-}" ]]; then
  JSON="$(mktemp -t paisalens-devices).json"
  trap 'rm -f "$JSON"' EXIT
  xcrun devicectl list devices --json-output "$JSON" >/dev/null
  DEVICE="$(/usr/bin/python3 - "$JSON" <<'PY'
import json, sys
d = json.load(open(sys.argv[1]))
for dev in d.get("result", {}).get("devices", []):
    hw = dev.get("hardwareProperties", {})
    if hw.get("platform") == "iOS" and hw.get("reality") == "physical":
        print(hw.get("udid") or dev.get("identifier")); break
PY
)"
fi
if [[ -z "$DEVICE" ]]; then
  echo "No iPhone found. Plug it in with a cable, unlock it and tap Trust." >&2
  exit 1
fi
echo "→ Device: $DEVICE"

echo "→ Building (Debug, signed with your Personal Team)…"
xcodebuild \
  -project PaisaLens.xcodeproj \
  -scheme PaisaLens \
  -configuration Debug \
  -destination "id=$DEVICE" \
  -derivedDataPath "$BUILD_DIR" \
  -allowProvisioningUpdates \
  DEVELOPMENT_TEAM="$TEAM_ID" \
  PRODUCT_BUNDLE_IDENTIFIER="$BUNDLE_ID" \
  CODE_SIGN_STYLE=Automatic \
  build

APP="$BUILD_DIR/Build/Products/Debug-iphoneos/PaisaLens.app"
echo "→ Installing ${APP}…"
# Installing over the existing app keeps your data. Never delete the app: that deletes the data.
xcrun devicectl device install app --device "$DEVICE" "$APP"

echo "→ Launching…"
if ! xcrun devicectl device process launch --device "$DEVICE" "$BUNDLE_ID"; then
  echo
  echo "Installed, but iOS refused to launch it. On the iPhone open"
  echo "Settings → General → VPN & Device Management → (your Apple ID) → Trust, then open Paisa Lens."
fi
echo "Done. Free signing lasts 7 days; run this script again to refresh (your data stays)."
