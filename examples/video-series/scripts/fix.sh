#!/usr/bin/env bash
# Sets variables on a stopped process, with a reason, and retries it from where it stopped.
#   scripts/fix.sh <businessKey> '<variables as JSON>' '<reason>'
set -euo pipefail
ENGINE="${ENGINE:-http://localhost:8096}"
ID=$(curl -s "$ENGINE/workflow/api/processes/by-key?businessKey=$1" | sed -n 's/^{"id":"\([^"]*\)".*/\1/p')
curl -sf -o /dev/null -X POST "$ENGINE/workflow/api/processes/$ID/variables" -H 'Content-Type: application/json' \
  -d "{\"set\": $2, \"reason\": \"$3\"}"
curl -sf -o /dev/null -X POST "$ENGINE/workflow/api/processes/$ID/retry"
echo "set $2 and retried"
