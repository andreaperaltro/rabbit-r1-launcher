#!/bin/bash
# Installs the latest launcher build on the R1 over Wi-Fi, without the cable.
# On the R1 first: Settings → Aggiorna via Wi-Fi → Accendi per 15 minuti (home network only).
# Usage: ./wifi-update.sh [IP:PORT] [app ...]
#   IP:PORT  the address shown on the R1 (optional: otherwise the last one, or found on the network)
#   app ...  mini-apps to send too (folders in apps/), e.g. ./wifi-update.sh impostazioni rullino
# At the end it disconnects; the R1 switches wireless debugging off by itself when the 15 minutes end.
set -euo pipefail
cd "$(dirname "$0")"
if [[ "${1:-}" =~ ^[0-9.]+:[0-9]+$ ]]; then export R1_ENDPOINT="$1"; shift; fi
export R1_WIFI=1
source ./_adb.sh
case "$ANDROID_SERIAL" in
  *:*|*_adb-tls-connect*) echo "→ R1 via Wi-Fi ($ANDROID_SERIAL)";;
  *) echo "→ R1 via cavo USB";;
esac
./build-install.sh
for a in "$@"; do ./push-app.sh "$a"; done
case "$ANDROID_SERIAL" in *:*|*_adb-tls-connect*) adb disconnect "$ANDROID_SERIAL" >/dev/null 2>&1 || true; echo "✓ scollegato dal Wi-Fi";; esac
