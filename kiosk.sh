#!/bin/bash
# Kiosk mode for the R1: only the launcher is visible.
#   ./kiosk.sh on   → hides status bar/notifications, disables home/recents gestures,
#                     disables the LineageOS home (Launcher3)
#   ./kiosk.sh off  → restores everything
# Note: the status bar flags reset when the R1 reboots → run "./kiosk.sh on" again (until then the
# launcher hides the status bar itself).
# (The R1 lacks the "device_admin" feature, so Android's true kiosk mode is unavailable.)
set -euo pipefail
source "$(dirname "$0")/_adb.sh"
case "${1:-on}" in
  on)
    adb shell pm disable-user --user 0 com.android.launcher3 >/dev/null
    adb shell cmd package set-home-activity dev.andrea.r1launcher/.MainActivity >/dev/null
    # gesture navigation without the bottom handle: no buttons on screen
    adb shell cmd overlay enable-exclusive --category com.android.internal.systemui.navbar.gestural >/dev/null 2>&1 || true
    adb shell cmd overlay enable org.lineageos.overlay.customization.navbar.nohint >/dev/null 2>&1 || true
    adb shell cmd statusbar send-disable-flag home recents search notification-peek statusbar-expansion system-icons clock notification-icons
    # the launcher keeps the (now empty) status bar shown only while this block is on: it is lost at every restart
    adb shell 'd=/sdcard/Android/data/dev.andrea.r1launcher/files; mkdir -p $d && settings get global boot_count > $d/kiosk-boot'
    adb shell settings put secure lockscreen.disabled 1 2>/dev/null || true
    # left edge: no Android back gesture, the launcher does its own slide-out back
    adb shell settings put secure back_gesture_inset_scale_left 0
    # screen turns off by itself after 3 min; no ambient display / lift-to-wake (they woke it right back up)
    adb shell settings put system screen_off_timeout 180000
    adb shell settings put secure doze_enabled 0
    adb shell settings put global stay_on_while_plugged_in 7     # screen stays on while on USB/charger
    adb shell settings put secure wake_gesture_enabled 0
    # brightness control in Settings writes the system brightness
    adb shell appops set dev.andrea.r1launcher WRITE_SETTINGS allow
    # side button service: (re)enable it, and let the launcher re-enable it if Android drops it
    adb shell pm grant dev.andrea.r1launcher android.permission.WRITE_SECURE_SETTINGS
    adb shell settings put secure enabled_accessibility_services dev.andrea.r1launcher/dev.andrea.r1launcher.ButtonService
    adb shell settings put secure accessibility_enabled 1
    adb shell am start -a android.intent.action.MAIN -c android.intent.category.HOME >/dev/null
    echo "✓ Kiosk on"
    ;;
  off)
    adb shell cmd statusbar send-disable-flag none
    adb shell rm -f /sdcard/Android/data/dev.andrea.r1launcher/files/kiosk-boot
    adb shell settings delete secure back_gesture_inset_scale_left >/dev/null
    adb shell settings delete secure doze_enabled >/dev/null
    adb shell settings put global stay_on_while_plugged_in 0
    adb shell settings put secure wake_gesture_enabled 1
    adb shell cmd overlay disable org.lineageos.overlay.customization.navbar.nohint >/dev/null 2>&1 || true
    adb shell cmd overlay enable-exclusive --category com.android.internal.systemui.navbar.threebutton >/dev/null 2>&1 || true
    adb shell pm enable com.android.launcher3 >/dev/null
    echo "✓ Kiosk off (Launcher3 re-enabled: it crashes on the R1, that's normal)"
    ;;
  *) echo "Usage: ./kiosk.sh on|off"; exit 1;;
esac
