#!/usr/bin/env bash
# Prints a process's variables, found by business key.
#   scripts/variables.sh <businessKey>
set -euo pipefail
ENGINE="${ENGINE:-http://localhost:8096}"
ID=$(curl -s "$ENGINE/workflow/api/processes/by-key?businessKey=$1" | sed -n 's/^{"id":"\([^"]*\)".*/\1/p')
curl -s "$ENGINE/workflow/api/processes/$ID/variables"
