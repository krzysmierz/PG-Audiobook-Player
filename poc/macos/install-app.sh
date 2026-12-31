#!/bin/sh
# Replaces the copy in /Applications with the one built by build-app.sh and opens it. Takes the same POC_VARIANT.
set -eu
cd "$(dirname "$0")"
name="PG Audiobook PoC${POC_VARIANT:+ $POC_VARIANT}"
app="/Applications/$name.app"
id=$(plutil -extract CFBundleIdentifier raw "build/$name.app/Contents/Info.plist")
running() { ps -axo pid=,comm= | awk -v path="$1" '{ pid = $1; sub(/^ *[0-9]+ /, ""); if ($0 == path) print pid }'; }
if [ -n "$(running "$app/Contents/MacOS/PocPlayer")" ]; then
  osascript -e "quit app id \"$id\""
  for _ in 1 2 3 4 5 6 7 8 9 10; do
    [ -z "$(running "$app/Contents/MacOS/PocPlayer")" ] && break
    sleep 1
  done
  [ -z "$(running "$app/Contents/MacOS/PocPlayer")" ] || { echo "Aplikacja nadal działa." >&2; exit 1; }
fi
rm -rf "$app"
ditto "build/$name.app" "$app"
# macOS keeps the old widget process after an update and then rejects everything it draws.
for pid in $(running "$app/Contents/PlugIns/PocWidget.appex/Contents/MacOS/PocWidget"); do kill "$pid"; done
open -g "$app"
