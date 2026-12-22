#!/usr/bin/env bash
# Completes the open task of a process through the forms engine's task API (/forms/api/tasks), with
# the values given — the way a form does when it is submitted.
#   scripts/complete-task.sh <businessKey> '<values as JSON>'
# e.g.
#   scripts/complete-task.sh REFUND-17 '{"amount": 150, "approved": true}'
#
# Acts as "mia", of the front-desk-managers group, with a token the app takes as it comes
# (workflow.security.trust-forwarded-token=true — a laptop-only shortcut for a login server).
set -euo pipefail
ENGINE="${ENGINE:-http://localhost:8096}"
b64() { openssl base64 -A | tr '+/' '-_' | tr -d '='; }
TOKEN="$(printf '{"alg":"none","typ":"JWT"}' | b64).$(printf '{"sub":"mia","preferred_username":"mia","realm_access":{"roles":["front-desk-managers"]}}' | b64)."
AUTH="Authorization: Bearer $TOKEN"

TASK=$(curl -s "$ENGINE/forms/api/tasks?businessKey=$1" -H "$AUTH" \
  | sed -n 's/^{"items":\[{"id":"\([^"]*\)".*/\1/p')
if [ -z "$TASK" ]; then
  echo "No open task for $1" >&2
  exit 1
fi
curl -s -o /dev/null -X POST "$ENGINE/forms/api/tasks/$TASK/claim" -H "$AUTH"
curl -s -o /dev/null -w '%{http_code}\n' -X POST "$ENGINE/forms/api/tasks/$TASK/complete" -H "$AUTH" \
  -H 'Content-Type: application/json' -d "{\"values\": $2}"
