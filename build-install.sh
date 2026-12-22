#!/bin/bash
# Rebuilds the launcher (Android app) and installs it on the R1.
set -euo pipefail
source "$(dirname "$0")/_adb.sh"
cd "$(dirname "$0")"
export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home}"
export PATH="$JAVA_HOME/bin:$PATH"
./gradlew -q assembleRelease
adb install -r -t app/build/outputs/apk/release/app-release.apk
# compile it now (Android would do it one day, while charging): starts faster
adb shell cmd package compile -m speed -f dev.andrea.r1launcher >/dev/null || true
adb shell cmd package set-home-activity dev.andrea.r1launcher/.MainActivity >/dev/null
# as the home app (not as an ordinary one): Android then brings it back by itself
adb shell am start -a android.intent.action.MAIN -c android.intent.category.HOME >/dev/null
echo "✓ Launcher installed"
