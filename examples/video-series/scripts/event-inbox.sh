#!/usr/bin/env bash
# Prints the events the local stand-in subscriber received from PUBLISH_EVENT steps (GET /fake/events), newest last.
#   scripts/event-inbox.sh
set -euo pipefail
curl -s "${ENGINE:-http://localhost:8096}/fake/events"
