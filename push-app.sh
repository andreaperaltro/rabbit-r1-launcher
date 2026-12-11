#!/bin/bash
# Copies a mini-app from apps/NAME to the R1 (via USB) and opens it.
# Usage: ./push-app.sh NAME
set -euo pipefail
source "$(dirname "$0")/_adb.sh"
cd "$(dirname "$0")"
NAME="${1:?Usage: ./push-app.sh NAME (folder inside apps/)}"
[ -f "apps/$NAME/index.html" ] || { echo "apps/$NAME/index.html not found"; exit 1; }
PKG=dev.andrea.r1launcher
TMP=/data/local/tmp/r1app-$NAME
adb shell rm -rf "$TMP"
adb push "apps/$NAME" "$TMP" >/dev/null
adb shell chmod -R a+rX "$TMP"
# run-as works because the launcher is a debug build: it copies into the app's private files/apps
adb shell "run-as $PKG sh -c 'mkdir -p files/apps && rm -rf files/apps/$NAME && cp -r $TMP files/apps/$NAME'"
adb shell rm -rf "$TMP"
adb shell am start -n $PKG/.MainActivity \
  -d "https://appassets.androidplatform.net/apps/$NAME/index.html" >/dev/null
echo "✓ $NAME sent to the R1 and opened"
