#!/usr/bin/env bash
# Prints the child processes a process's PROCESS steps started (what each one is, how it went, its variables).
#   scripts/children.sh <businessKey>
set -euo pipefail
ENGINE="${ENGINE:-http://localhost:8096}"
ID=$(curl -s "$ENGINE/workflow/api/processes/by-key?businessKey=$1" | jq -r .id)
for step in $(curl -s "$ENGINE/workflow/api/processes/$ID/steps" | jq -r '.[].id'); do
  # A child's business key is parent:<the id of the step execution that started it>.
  child=$(curl -s "$ENGINE/workflow/api/processes?businessKey=parent:$step" | jq -r '.content[0].id // empty')
  [ -z "$child" ] || curl -s "$ENGINE/workflow/api/processes/$child" | jq -c '{definitionId, status, variables}'
done
