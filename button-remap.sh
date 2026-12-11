#!/bin/bash
# Side button: single press = the app's action (Camera shoots), double press = sleep,
# hold 3 s = power menu (logic in SideButton.kt / ButtonService.kt).
# Android keeps KEYCODE_POWER for itself, so this maps the button to F12 with the WAKE flag
# (it still turns the screen on) using keylayout files in /data/system/devices/keylayout.
# Nothing is flashed: undo everything with ./button-revert.sh
# Needs "Rooted debugging" (adb root) in Developer options.
set -euo pipefail
cd "$(dirname "$0")"
source ./_adb.sh
adb root
sleep 4
source ./_adb.sh            # adbd restarted: find the R1 again
adb wait-for-device
KL=/data/system/devices/keylayout
adb shell "mkdir -p $KL"
printf 'key 116   F12   WAKE\n' | adb shell "cat > $KL/mtk-pmic-keys.kl"
printf 'key 114   VOLUME_DOWN\nkey 116   F12   WAKE\n' | adb shell "cat > $KL/mtk-kpd.kl"
adb shell "chown -R system:system /data/system/devices && chmod 755 /data/system/devices $KL && chmod 644 $KL/*.kl && restorecon -R /data/system/devices"
# the button events reach the launcher through its accessibility service
adb shell settings put secure enabled_accessibility_services dev.andrea.r1launcher/dev.andrea.r1launcher.ButtonService
adb shell settings put secure accessibility_enabled 1
adb shell settings put secure camera_double_tap_power_gesture_disabled 1
echo "Restarting Android (not a reboot) to load the new layout..."
adb shell "stop; start"
sleep 25
adb shell dumpsys input | grep -A12 -E "mtk-pmic-keys|mtk-kpd" | grep -E "Name|KeyLayoutFile" || true
echo "✓ Done. Test: press once (app action), twice (sleep), press again (must wake). Undo: ./button-revert.sh"
