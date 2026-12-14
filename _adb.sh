# Picks the R1 for adb: via the USB cable. Sourced by the other scripts.
# Without the cable it falls back to Wi-Fi, which works only while "Aggiorna via Wi-Fi" is on in the
# R1's Settings (15 minutes, home network only: on this GSI adb asks for no authorization, so it is
# never left on). R1_WIFI=0 = cable only. R1_ENDPOINT=IP:PORT = connect to that address.
# The USB serial is read from $R1_SERIAL or from the file .r1_serial (not in git);
# without it, the first USB device that is not a Wi-Fi connection is used.
R1_USB="${R1_SERIAL:-$(cat "$(dirname "${BASH_SOURCE[0]}")/.r1_serial" 2>/dev/null)}"
[ -z "$R1_USB" ] && R1_USB=$(adb devices | awk 'NR>1 && $2=="device" && $1 !~ /:|_adb-tls-connect/ {print $1; exit}')
if [ -n "$R1_USB" ] && adb devices | grep -q "^$R1_USB[[:space:]]*device"; then
  export ANDROID_SERIAL=$R1_USB
elif [ "${R1_WIFI:-1}" = 0 ]; then
  echo "R1 non trovato: collega il cavo USB" >&2
  exit 1
else
  pick() { adb devices | awk '/_adb-tls-connect|:[0-9]+[ \t]+device/ && $2=="device" {print $1; exit}'; }
  W=$(pick)
  LAST="$(dirname "${BASH_SOURCE[0]}")/.r1_endpoint"
  [ -n "${R1_ENDPOINT:-}" ] && adb connect "$R1_ENDPOINT" >/dev/null 2>&1 && W=$(pick)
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
    if [ -z "$EP" ]; then
      # on macOS an adb server started before the Wi-Fi was up sees no mDNS / gets "No route to host"
      adb kill-server >/dev/null 2>&1; adb start-server >/dev/null 2>&1; sleep 3
      EP=$(adb mdns services 2>/dev/null | awk '/_adb-tls-connect/ {print $NF; exit}')
    fi
    [ -n "$EP" ] && adb connect "$EP" >/dev/null 2>&1
    W=$(pick)
  fi
  if [ -z "$W" ]; then
    echo "R1 non trovato: collega il cavo, oppure sull'R1 apri Settings → Aggiorna via Wi-Fi → Accendi per 15 minuti (stessa rete del Mac)" >&2
    exit 1
  fi
  export ANDROID_SERIAL=$W
  case "$W" in *:*) echo "$W" > "$LAST";; esac
fi
