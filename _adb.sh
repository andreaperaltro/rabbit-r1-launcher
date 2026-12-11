# Picks the R1 for adb: via the USB cable. Sourced by the other scripts.
# Wi-Fi (wireless debugging) only with R1_WIFI=1: on this GSI adb asks for no authorization
# (ro.adb.secure=0), so wireless debugging should stay off except briefly on a trusted network.
# The USB serial is read from $R1_SERIAL or from the file .r1_serial (not in git);
# without it, the first USB device that is not a Wi-Fi connection is used.
R1_USB="${R1_SERIAL:-$(cat "$(dirname "${BASH_SOURCE[0]}")/.r1_serial" 2>/dev/null)}"
[ -z "$R1_USB" ] && R1_USB=$(adb devices | awk 'NR>1 && $2=="device" && $1 !~ /:|_adb-tls-connect/ {print $1; exit}')
if [ -n "$R1_USB" ] && adb devices | grep -q "^$R1_USB[[:space:]]*device"; then
  export ANDROID_SERIAL=$R1_USB
elif [ "${R1_WIFI:-0}" != 1 ]; then
  echo "R1 non trovato: collega il cavo USB (per il Wi-Fi: R1_WIFI=1 e debug wireless acceso)" >&2
  exit 1
else
  pick() { adb devices | awk '/_adb-tls-connect|:[0-9]+[ \t]+device/ && $2=="device" {print $1; exit}'; }
  W=$(pick)
  LAST="$(dirname "${BASH_SOURCE[0]}")/.r1_endpoint"
  if [ -z "$W" ] && [ -f "$LAST" ]; then
    # last known address; on macOS a stale adb server can get "No route to host": restart it once
    if ! adb connect "$(cat "$LAST")" 2>&1 | grep -q "^connected\|already"; then
      adb kill-server >/dev/null 2>&1; adb start-server >/dev/null 2>&1
      adb connect "$(cat "$LAST")" >/dev/null 2>&1
    fi
    W=$(pick)
  fi
  if [ -z "$W" ]; then
    # look for the R1 on the Wi-Fi network (mDNS) and connect
    EP=$(adb mdns services 2>/dev/null | awk '/_adb-tls-connect/ {print $NF; exit}')
    [ -n "$EP" ] && adb connect "$EP" >/dev/null 2>&1
    W=$(pick)
  fi
  if [ -z "$W" ]; then
    echo "R1 non trovato: collega il cavo, oppure controlla che R1 e Mac siano sulla stessa rete Wi-Fi" >&2
    exit 1
  fi
  export ANDROID_SERIAL=$W
  case "$W" in *:*) echo "$W" > "$LAST";; esac
fi
