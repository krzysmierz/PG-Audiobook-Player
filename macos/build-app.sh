#!/bin/sh
# Builds a universal .app in macos/build.
# PG_VARIANT=proba makes a separate copy with its own data. PG_SIGN is a signing identity, ad hoc by default (D-12).
set -eu
cd "$(dirname "$0")"
# Anything else could lead `rm -rf` to another app.
case ${PG_VARIANT:-} in *[!A-Za-z0-9-]*) echo "PG_VARIANT: tylko litery, cyfry i łącznik." >&2; exit 1 ;; esac
variant=${PG_VARIANT:-}
name="PG Audiobook Player${variant:+ $variant}"
swift build -c release --product App --arch arm64 --arch x86_64
bin=$(swift build -c release --arch arm64 --arch x86_64 --show-bin-path)
app="build/$name.app"
rm -rf "$app"
mkdir -p "$app/Contents/MacOS" "$app/Contents/Resources"
cp "$bin/App" "$app/Contents/MacOS/App"
cp -R Resources/ "$app/Contents/Resources/"
cp -R ../architektura/migracje "$app/Contents/Resources/migracje"
plist="$app/Contents/Info.plist"
cp Info.plist "$plist"
plutil -replace CFBundleIdentifier -string "pg.audiobook.player${variant:+.$variant}" "$plist"
plutil -replace CFBundleName -string "$name" "$plist"
plutil -replace CFBundleVersion -string "$(date +%Y%m%d%H%M%S)" "$plist"
plutil -replace PgDataFolder -string "$name" "$plist"
# The separate copy listens beside the real one, and the test app on the phone knows its port.
[ -z "$variant" ] || plutil -replace PgLinkPort -integer 47822 "$plist"
codesign --force --sign "${PG_SIGN:--}" "$app"
echo "$app"
