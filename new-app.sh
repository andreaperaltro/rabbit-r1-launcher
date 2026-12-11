#!/bin/bash
# Creates a new mini-app by copying the "hello" example.
# Usage: ./new-app.sh NAME "Name shown" "emoji"
set -euo pipefail
cd "$(dirname "$0")"
NAME="${1:?Usage: ./new-app.sh NAME [\"Name\"] [emoji]}"
[ -e "apps/$NAME" ] && { echo "apps/$NAME already exists"; exit 1; }
cp -R apps/hello "apps/$NAME"
cat > "apps/$NAME/manifest.json" <<JSON
{
  "name": "${2:-$NAME}",
  "icon": "${3:-✨}",
  "description": ""
}
JSON
echo "✓ Created apps/$NAME: edit apps/$NAME/index.html, then ./push-app.sh $NAME"
