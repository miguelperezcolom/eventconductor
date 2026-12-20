#!/usr/bin/env bash
# Prints every run of a business key, oldest first (a CONTINUE_AS_NEW chain, or a reused key), with its steps counted.
#   scripts/runs.sh <businessKey>
set -euo pipefail
ENGINE="${ENGINE:-http://localhost:8096}"
for id in $(curl -s "$ENGINE/workflow/api/processes?businessKey=$1&size=100" | jq -r '.content | sort_by(.created)[].id'); do
  steps=$(curl -s "$ENGINE/workflow/api/processes/$id/steps" | jq length)
  curl -s "$ENGINE/workflow/api/processes/$id" | jq -c --argjson steps "$steps" \
    '{id: .id[0:8], month: .variables.month, points: .variables.points, steps: $steps, outcome, next: (.continuedAs // "")[0:8]}'
done
