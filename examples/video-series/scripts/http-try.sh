#!/usr/bin/env bash
# Tries one step of a definition read from stdin, without starting a process (POST /workflow/api/try/step).
#   scripts/http-try.sh <stepId> '<variables as JSON>' [render|execute] < workflow.ec.yaml
set -euo pipefail
ENGINE="${ENGINE:-http://localhost:8096}"
jq -n --rawfile d /dev/stdin --arg s "$1" --argjson v "$2" --arg m "${3:-render}" \
  '{definition: $d, stepId: $s, variables: $v, mode: $m}' |
  curl -s -X POST "$ENGINE/workflow/api/try/step" -H 'Content-Type: application/json' -d @-
