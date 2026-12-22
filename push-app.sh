#!/bin/bash
# Copies a mini-app from apps/NAME to the R1 (via USB) and opens it.
# Usage: ./push-app.sh NAME
set -euo pipefail
source "$(dirname "$0")/_adb.sh"
cd "$(dirname "$0")"
NAME="${1:?Usage: ./push-app.sh NAME (folder inside apps/)}"
[ -f "apps/$NAME/index.html" ] || { echo "apps/$NAME/index.html not found"; exit 1; }
PKG=dev.andrea.r1launcher
# adb puts it in the launcher's folder on the shared storage (no other app can write there) and the
# launcher moves it in among its apps and opens it
DIR=/sdcard/Android/data/$PKG/files/push
TMP=/data/local/tmp/r1app-$NAME                    # adb push can't create folders in there directly
adb shell rm -rf "$TMP"
adb push "apps/$NAME" "$TMP" >/dev/null
adb shell "mkdir -p $DIR && rm -rf $DIR/$NAME && cp -r $TMP $DIR/$NAME && rm -rf $TMP"
adb shell am start -n $PKG/.MainActivity -a $PKG.PUSH_APP --es name "$NAME" >/dev/null
for _ in $(seq 40); do adb shell "[ -e $DIR/$NAME ]" || { echo "✓ $NAME sent to the R1 and opened"; exit 0; }; sleep 0.25; done
echo "the launcher did not take $NAME (is it up to date? ./build-install.sh)" >&2; exit 1
