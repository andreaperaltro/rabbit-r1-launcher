#!/bin/bash
# Live mode: serves apps/NAME from the Mac on port 8080 and makes it reachable
# from the R1 as http://localhost:8080 (via USB). On the R1 open "Dev (dal Mac)".
# Save the file on the Mac and press "back" + reopen Dev (or reload) to see changes.
set -euo pipefail
source "$(dirname "$0")/_adb.sh"
cd "$(dirname "$0")"
NAME="${1:?Usage: ./dev.sh NAME}"
adb reverse tcp:8080 tcp:8080 >/dev/null
echo "Serving apps/$NAME on http://localhost:8080 (Ctrl+C to stop)"
cd "apps/$NAME" && python3 -m http.server 8080 --bind 127.0.0.1
