#!/usr/bin/env bash
# Puts the local PMS stand-in in maintenance: its next N registrations answer 503.
#   scripts/http-pms-busy.sh <N>
set -euo pipefail
curl -s -X POST "${ENGINE:-http://localhost:8096}/fake/pms/maintenance?calls=${1:-1}"
echo
