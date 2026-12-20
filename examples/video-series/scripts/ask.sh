#!/usr/bin/env bash
# Invokes a process and waits for its answer (the REPLY step's): the HTTP status and the time, then the answer.
#   scripts/ask.sh <definitionId> <businessKey> '<variables as JSON>'
# e.g.
#   scripts/ask.sh restaurant-table TABLE-1 '{"restaurant": "terrace", "time": "21:00", "guests": 2}'
set -euo pipefail
OUT=$(curl -s -w '\nHTTP %{http_code} in %{time_total} s' -X POST \
  "${ENGINE:-http://localhost:8096}/workflow/api/definitions/$1/invocations" \
  -H 'Content-Type: application/json' -H "Idempotency-Key: ask-$2" \
  -d "{\"businessKey\": \"$2\", \"variables\": $3}")
echo "${OUT##*$'\n'}"
echo "${OUT%$'\n'*}" | jq '{outcome, reply, error, processStatus} | with_entries(select(.value != null))'
