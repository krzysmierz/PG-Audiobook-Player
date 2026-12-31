#!/bin/sh
# Replaces the copy in /Applications with the one built by build-app.sh and opens it. Takes the same POC_VARIANT.
set -eu
cd "$(dirname "$0")"
# Anything else could lead `rm -rf` to another app.
case ${POC_VARIANT:-} in *[!A-Za-z0-9-]*) echo "POC_VARIANT: tylko litery, cyfry i łącznik." >&2; exit 1 ;; esac
name="PG Audiobook PoC${POC_VARIANT:+ $POC_VARIANT}"
app="/Applications/$name.app"
running() { ps -axo pid=,comm= | awk -v path="$1" '{ pid = $1; sub(/^ *[0-9]+ /, ""); if ($0 == path) print pid }'; }
# An interrupted build leaves an unsigned bundle, which must not replace a working app.
codesign --verify --deep --strict "build/$name.app" || { echo "Najpierw build-app.sh." >&2; exit 1; }
# Asks by process, because the copy in `build` has the same identifier.
for pid in $(running "$app/Contents/MacOS/PocPlayer"); do
  osascript -l JavaScript -e "ObjC.import('AppKit'); \$.NSRunningApplication.runningApplicationWithProcessIdentifier($pid).terminate" >/dev/null
done
for _ in 1 2 3 4 5 6 7 8 9 10; do
  [ -z "$(running "$app/Contents/MacOS/PocPlayer")" ] && break
  sleep 1
done
[ -z "$(running "$app/Contents/MacOS/PocPlayer")" ] || { echo "Aplikacja nadal działa." >&2; exit 1; }
rm -rf "$app"
ditto "build/$name.app" "$app"
# macOS keeps the old widget process after an update and then rejects everything it draws.
for pid in $(running "$app/Contents/PlugIns/PocWidget.appex/Contents/MacOS/PocWidget"); do kill "$pid" || true; done
open -g "$app"
