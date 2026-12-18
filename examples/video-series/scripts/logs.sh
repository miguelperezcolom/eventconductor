#!/usr/bin/env bash
# Prints a process's log messages (oldest first), found by business key.
#   scripts/logs.sh <businessKey> [grep pattern]
set -euo pipefail
ENGINE="${ENGINE:-http://localhost:8096}"
ID=$(curl -s "$ENGINE/workflow/api/processes/by-key?businessKey=$1" | sed -n 's/^{"id":"\([^"]*\)".*/\1/p')
curl -s "$ENGINE/workflow/api/processes/$ID/logs" | jq -r '.[].message' | grep -E "${2:-.}"
