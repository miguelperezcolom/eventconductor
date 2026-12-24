#!/usr/bin/env bash
# ci.yml's `maven-deps` job, on GitHub's runners, when this checkout's pom.xml files differ from main's: downloads once
# what the run's Maven jobs need on top of main's shared repository, and leaves the difference in ~/.m2/delta for the
# job to save as maven-delta-v1-<hash of the pom.xml files>. The other jobs restore it after main's entry
# (.github/actions/maven), so a dependency bump reaches Central once per run, not once per job.
#
# Central answers 403 to an address it blocks, and GitHub's runners share addresses. Retrying a 403 does not help, so
# Maven's retries cover 429 only. Here, when the only failure is a 403 from Central, the whole download is tried once
# more after three minutes; if that fails too, the job says so plainly and the other jobs do not start.
set -euo pipefail
cd "$(dirname "$0")/../.."

repo=~/.m2/repository
marker=$(mktemp)
log=$(mktemp)

download() { .github/scripts/warm-maven.sh -fae 2>&1 | tee "$log"; return "${PIPESTATUS[0]}"; }
central_403() { grep -Eq 'status code: 403.*(repo\.maven\.apache\.org|repo1\.maven\.org)|(repo\.maven\.apache\.org|repo1\.maven\.org).*status code: 403' "$log"; }

if ! download; then
  if central_403; then
    echo "::warning::Maven Central answered 403 to this runner's address; trying once more in three minutes"
    sleep 180
    if ! download; then
      if central_403; then
        echo "::error::Maven Central refused GitHub's runner address (403) twice. Re-run this job; it will most likely get another address. Or run CI on our own runners (repository variable SELF_HOSTED)."
      fi
      exit 1
    fi
  else
    exit 1
  fi
fi

# The difference: what this run downloaded. Never a module of this repository (every job builds those from its own
# commit, and on a release branch they are not SNAPSHOTs), never a SNAPSHOT, nothing Playwright's driver bundle.
mkdir -p ~/.m2/delta
( cd "$repo" && find . -type f -newer "$marker" \
    -not -path './io/mateu/workflow/*' -not -path '*-SNAPSHOT/*' -not -path './com/microsoft/playwright/driver-bundle/*' \
    -print0 | tar --null -T - -cf - ) | tar -xpf - -C ~/.m2/delta
echo "maven-deps: $(find ~/.m2/delta -type f | wc -l) files, $(du -sh ~/.m2/delta | cut -f1) on top of main's repository"
rm -f "$marker" "$log"
