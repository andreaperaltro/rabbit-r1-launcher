#!/bin/bash
# Rebuilds the launcher (Android app) and installs it on the R1.
set -euo pipefail
source "$(dirname "$0")/_adb.sh"
cd "$(dirname "$0")"
export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home}"
export PATH="$JAVA_HOME/bin:$PATH"
./gradlew -q assembleDebug
adb install -r -t app/build/outputs/apk/debug/app-debug.apk
adb shell cmd package set-home-activity dev.andrea.r1launcher/.MainActivity >/dev/null
echo "✓ Launcher installed"
