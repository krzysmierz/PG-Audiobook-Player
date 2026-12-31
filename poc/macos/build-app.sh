#!/bin/sh
# Builds a universal .app with its widget in poc/macos/build.
# POC_VARIANT=proba makes a separate copy with its own data. POC_SIGN is a signing identity, ad hoc by default.
set -eu
cd "$(dirname "$0")"
# Anything else could lead `rm -rf` to another app.
case ${POC_VARIANT:-} in *[!A-Za-z0-9-]*) echo "POC_VARIANT: tylko litery, cyfry i łącznik." >&2; exit 1 ;; esac
variant=${POC_VARIANT:-}
sign=${POC_SIGN:--}
name="PG Audiobook PoC${variant:+ $variant}"
id="pg.audiobook.poc${variant:+.$variant}"
swift build -c release --arch arm64 --arch x86_64
bin=$(swift build -c release --arch arm64 --arch x86_64 --show-bin-path)
app="build/$name.app"
widget="$app/Contents/PlugIns/PocWidget.appex"
rm -rf "$app"
mkdir -p "$app/Contents/MacOS" "$widget/Contents/MacOS"
cp "$bin/PocPlayer" "$app/Contents/MacOS/PocPlayer"
cp "$bin/PocWidget" "$widget/Contents/MacOS/PocWidget"
# A new version tells the widget service that the extension has changed.
version=$(date +%Y%m%d%H%M%S)
describe() {
  cp "$1" "$2"
  plutil -replace CFBundleIdentifier -string "$3" "$2"
  plutil -replace CFBundleName -string "$name" "$2"
  plutil -replace CFBundleDisplayName -string "$name" "$2"
  plutil -replace CFBundleVersion -string "$version" "$2"
  plutil -replace PocDataFolder -string "$name" "$2"
}
describe Info.plist "$app/Contents/Info.plist" "$id"
describe Widget-Info.plist "$widget/Contents/Info.plist" "$id.widget"
# A read-only exception instead of an App Group, which needs a team identifier in the signature.
rights=$(mktemp)
trap 'rm -f "$rights"' EXIT
cat > "$rights" <<PLIST
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
	<key>com.apple.security.app-sandbox</key><true/>
	<key>com.apple.security.temporary-exception.files.home-relative-path.read-only</key>
	<array><string>/Library/Application Support/$name/now-playing.json</string></array>
</dict>
</plist>
PLIST
codesign --force --sign "$sign" --entitlements "$rights" "$widget"
codesign --force --sign "$sign" "$app"
echo "$app"
