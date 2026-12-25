#!/usr/bin/env python3
"""Writes the SideStore/AltStore source (apps.json) for a release.
Usage: make-source.py <ipa> <version> <build> <tag> <out.json> [notes]"""
import json, os, sys, datetime, plistlib, zipfile
ipa, version, build, tag, out = sys.argv[1:6]
notes = sys.argv[6] if len(sys.argv) > 6 else f"Paisa Lens {version}"
repo = "shubham-yadav-git/paisa-lens"
raw = f"https://raw.githubusercontent.com/{repo}/main"
with zipfile.ZipFile(ipa) as z:
    info = plistlib.loads(z.read("Payload/PaisaLens.app/Info.plist"))
min_os = info.get("MinimumOSVersion", "17.0")
privacy = {k: v for k, v in info.items() if k.endswith("UsageDescription")}
source = {
    "name": "Paisa Lens",
    "identifier": "com.shubhamy.paisalens.source",
    "subtitle": "Your money patterns. Your phone only.",
    "website": f"https://github.com/{repo}",
    "iconURL": f"{raw}/docs/icon-512.png",
    "tintColor": "#0F5E5C",
    "apps": [{
        "name": "Paisa Lens",
        "bundleIdentifier": "com.shubhamy.paisalens",
        "developerName": "Shubham Yadav",
        "subtitle": "Private spending insights. No internet, no ads.",
        "localizedDescription": (
            "Paisa Lens shows where your money goes: monthly spend, categories, merchants, "
            "habits and fixed commitments. Bank SMS and emails arrive through Shortcuts "
            "automations; statements (PDF, CSV) and Google Takeout email exports can be imported. "
            "Everything stays on your iPhone: no internet, no account, no ads, no tracking."),
        "iconURL": f"{raw}/docs/icon-512.png",
        "tintColor": "#0F5E5C",
        "category": "lifestyle",
        "versions": [{
            "version": version,
            "buildVersion": build,
            "date": datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
            "localizedDescription": notes,
            "downloadURL": f"https://github.com/{repo}/releases/download/{tag}/PaisaLens.ipa",
            "size": os.path.getsize(ipa),
            "minOSVersion": min_os,
        }],
        "appPermissions": {"entitlements": [], "privacy": privacy},
    }],
    "news": [],
}
with open(out, "w") as f:
    json.dump(source, f, indent=2, ensure_ascii=False)
print(f"→ {out}")
