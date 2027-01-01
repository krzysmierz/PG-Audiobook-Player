#!/bin/sh
# Replaces the copy in /Applications with the one built by build-app.sh and opens it. Takes the same PG_VARIANT.
set -eu
cd "$(dirname "$0")"
# Anything else could lead `rm -rf` to another app.
case ${PG_VARIANT:-} in *[!A-Za-z0-9-]*) echo "PG_VARIANT: tylko litery, cyfry i łącznik." >&2; exit 1 ;; esac
name="PG Audiobook Player${PG_VARIANT:+ $PG_VARIANT}"
app="/Applications/$name.app"
running() { ps -axo pid=,comm= | awk -v path="$app/Contents/MacOS/App" '{ pid = $1; sub(/^ *[0-9]+ /, ""); if ($0 == path) print pid }'; }
# An interrupted build leaves an unsigned bundle, which must not replace a working app.
codesign --verify --deep --strict "build/$name.app" || { echo "Najpierw build-app.sh." >&2; exit 1; }
# Asks by process, because the copy in `build` has the same identifier.
for pid in $(running); do
  osascript -l JavaScript -e "ObjC.import('AppKit'); \$.NSRunningApplication.runningApplicationWithProcessIdentifier($pid).terminate" >/dev/null
done
for _ in 1 2 3 4 5 6 7 8 9 10; do
  [ -z "$(running)" ] && break
  sleep 1
done
[ -z "$(running)" ] || { echo "Aplikacja nadal działa." >&2; exit 1; }
rm -rf "$app"
ditto "build/$name.app" "$app"
open -g "$app"
