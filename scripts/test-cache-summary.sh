#!/usr/bin/env bash
# test-cache-summary.sh <maven log> — which modules a build restored from the test-result cache (TEST-CACHE.md).
# Prints the list; in GitHub Actions it also goes to the job summary. Exit status 0 either way.
#
# test-cache-summary.sh --assert-none <maven log> — exit 1 if ANY module was restored from the cache. Releases and
# the nightly run it: a build that must run every test fails if one was skipped by the cache.
set -euo pipefail

assert=false
if [ "${1:-}" = --assert-none ]; then assert=true; shift; fi
log=${1:?usage: test-cache-summary.sh [--assert-none] <maven log>}

# The extension logs "Found cached build, restoring <groupId:artifactId> from cache by checksum <sha>" for each module
# it restores, then "Skipping plugin execution (cached): …" for each goal it did not run.
restored=$(sed -n 's/.*Found cached build, restoring \([^ ]*\) from cache by checksum \([^ ]*\).*/\1 \2/p' "$log" | sort -u)
skipped_goals=$(grep -c 'Skipping plugin execution (cached)' "$log" || true)
count=$(printf '%s' "$restored" | grep -c . || true)

if [ "$assert" = true ]; then
  if [ "$count" -gt 0 ] || [ "$skipped_goals" -gt 0 ]; then
    echo "::error::$count module(s) were restored from the test-result cache in a build that must run every test:"
    printf '%s\n' "$restored"
    exit 1
  fi
  echo "test-result cache: not used (every module was built and tested)"
  exit 0
fi

{
  if [ "$count" -eq 0 ]; then
    echo "Restored from the test-result cache: 0 modules (everything was built and tested)."
  else
    echo "Restored from the test-result cache: $count module(s) — their tests did NOT run in this build; the result is the"
    echo "one stored by an earlier successful build with the same inputs (checksum below). TEST-CACHE.md says how to check one."
    echo
    printf '%s\n' "$restored" | sed 's/^/    /'
  fi
} | tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"
