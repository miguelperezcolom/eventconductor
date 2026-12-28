#!/usr/bin/env bash
# The chaos campaign in one command (needs Docker, JDK 21, Maven and Python 3).
#
#   scripts/chaos/run.sh --cell kafka-postgres [--seed 7] [--duration 8] [--rate 2] [--no-faults] [--keep]
#   scripts/chaos/run.sh --all [--seed 7] [--duration 8]
#   scripts/chaos/run.sh --soak [--duration 60] [--rate 4]
#   scripts/chaos/run.sh --list
#
# A cell is <mode>-<database>[-secure]: every worker transport (in-process Java, Kafka, HTTP long-poll in Java and
# Python, SSE, gRPC) runs in every cell, side by side on the same queues. --seed fixes the workload and the fault
# schedule, so a failure is reproduced by rerunning its cell with its seed. Images are built once from this
# checkout (--no-build to reuse them). Prints the verdict; the report is modules/workflow-chaos/reports/<cell>-s<seed>.json.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
CAMPAIGN="$ROOT/modules/workflow-chaos/campaign"
CELL="" ALL="" SOAK="" SEED="${CHAOS_SEED:-$(( RANDOM % 100000 ))}" DURATION=8 RATE="" BUILD=1 EXTRA=()
while [ $# -gt 0 ]; do
  case "$1" in
    --cell) CELL="$2"; shift ;;
    --all) ALL=1 ;;
    --soak) SOAK=1 ;;
    --seed) SEED="$2"; shift ;;
    --duration) DURATION="$2"; shift ;;
    --rate) RATE="$2"; shift ;;
    --no-build) BUILD="" ;;
    --no-faults|--keep) EXTRA+=("$1") ;;
    --drain|--nodes|--cells|--burst) EXTRA+=("$1" "$2"); shift ;;
    --list) exec python3 "$CAMPAIGN/campaign.py" list ;;
    -h|--help) sed -n '2,13p' "$0"; exit 0 ;;
    *) echo "unknown option $1" >&2; exit 2 ;;
  esac
  shift
done
[ -n "$CELL$ALL$SOAK" ] || { echo "give --cell <cell>, --all or --soak (--list shows the cells)" >&2; exit 2; }
echo "chaos seed: $SEED"
if [ -n "$BUILD" ]; then MAVEN_REPO="${MAVEN_REPO:-}" bash "$CAMPAIGN/build.sh"; fi
ARGS=(--seed "$SEED" --minutes "$DURATION" ${RATE:+--rate "$RATE"} ${EXTRA[@]+"${EXTRA[@]}"})
if [ -n "$SOAK" ]; then exec python3 "$CAMPAIGN/campaign.py" soak "${ARGS[@]}"; fi
if [ -n "$ALL" ]; then exec python3 "$CAMPAIGN/campaign.py" matrix "${ARGS[@]}"; fi
exec python3 "$CAMPAIGN/campaign.py" run --cell "$CELL" "${ARGS[@]}"
