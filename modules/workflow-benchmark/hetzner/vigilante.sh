#!/bin/bash
# vigilante.sh <hours>: deletes everything at that time, whatever is going on
cd "$(dirname "$0")"; end=$(( $(date +%s) + $1*3600 )); while [ $(date +%s) -lt $end ]; do sleep 30; done; for i in 1 2 3; do ./down.sh && exit 0; sleep 60; done
