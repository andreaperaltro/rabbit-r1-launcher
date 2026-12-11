#!/bin/bash
# Undoes button-remap.sh: the side button is POWER again (single press = sleep).
# If the screen is off and the button does not wake it: plug in the USB cable and run this script.
set -euo pipefail
cd "$(dirname "$0")"
source ./_adb.sh
adb shell input keyevent WAKEUP || true
adb root
sleep 4
source ./_adb.sh
adb wait-for-device
adb shell "rm -f /data/system/devices/keylayout/mtk-pmic-keys.kl /data/system/devices/keylayout/mtk-kpd.kl"
adb shell "stop; start"
sleep 25
adb shell dumpsys input | grep -A12 -E "mtk-pmic-keys|mtk-kpd" | grep -E "Name|KeyLayoutFile" || true
echo "✓ Side button back to normal (POWER)."
