#!/bin/sh
# Builds a universal, ad hoc signed .app in poc/macos/build.
set -eu
cd "$(dirname "$0")"
swift build -c release --arch arm64 --arch x86_64
bin=$(swift build -c release --arch arm64 --arch x86_64 --show-bin-path)
app="build/PG Audiobook PoC.app"
mkdir -p "$app/Contents/MacOS"
cp "$bin/PocPlayer" "$app/Contents/MacOS/PocPlayer"
cp Info.plist "$app/Contents/Info.plist"
codesign --force --sign - "$app"
echo "$app"
