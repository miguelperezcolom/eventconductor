#!/usr/bin/env bash
# Prints the charges the local card gateway stand-in has made, and how many requests each one took.
#   scripts/charges.sh
set -euo pipefail
curl -s "${ENGINE:-http://localhost:8096}/fake/card-gateway/charges" | jq -c '.[]'
