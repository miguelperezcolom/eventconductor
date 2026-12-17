#!/usr/bin/env bash
# Merges the Dependabot pull requests that are ready, in one or more repositories.
# Run every weekend by a scheduled cloud task (Saturday and Sunday 02:00 Europe/Madrid) over
# eventconductor, mateu and modux. A pull request is merged only when:
#   - it bumps a patch or minor version (read from the "from X to Y" title; a group update is read
#     from the table in its body). A major bump, a 0.x -> 0.y bump or a title it cannot read waits
#     for a person and gets the `major-bump` label: majors are where breaking changes live (Maven
#     3.10 and protobuf once merged green and broke a release image);
#   - GitHub reports it CLEAN (required checks passed, no conflicts) AND it has at least one check,
#     every one of them passed (so a repository with no branch protection is gated too).
# With RERUN=true (Saturday) the failed runs of the others are re-run once, so Sunday can merge them.
# Conflicting ones get "@dependabot rebase". It never checks out or runs the pull requests' code.
#
# Usage: REPOS="owner/a owner/b" [RERUN=true] [DRY_RUN=true] .github/scripts/dependabot-weekend-merge.sh
# Needs an authenticated gh (GH_TOKEN) with write access to the repositories.
set -euo pipefail
REPOS="${REPOS:-${REPO:?set REPOS}}"; RERUN="${RERUN:-false}"; DRY_RUN="${DRY_RUN:-false}"

# "from 1.2.3 to 1.3.0" → patch | minor | major | unknown
bump_kind() {
  local from to
  from=$(sed -nE 's/.* from v?([0-9][^ ]*) to v?([0-9][^ ]*).*/\1/p' <<<"$1")
  to=$(sed -nE 's/.* from v?([0-9][^ ]*) to v?([0-9][^ ]*).*/\2/p' <<<"$1")
  [ -z "$from" ] || [ -z "$to" ] && { echo unknown; return; }
  IFS=. read -r fa fb _ <<<"$from"; IFS=. read -r ta tb _ <<<"$to"
  [[ "$fa" =~ ^[0-9]+$ && "$ta" =~ ^[0-9]+$ ]] || { echo unknown; return; }
  # 0.x: a minor bump is breaking by semver convention.
  if [ "$fa" != "$ta" ]; then echo major
  elif [ "$fa" = 0 ] && [ "${fb:-}" != "${tb:-}" ]; then echo major
  elif [ "${fb:-}" != "${tb:-}" ]; then echo minor
  else echo patch; fi
}

summary=()
note() { echo "$1"; summary+=("$1"); }

# All checks of a pull request finished and passed, and there is at least one.
checks_green() {
  gh pr view "$1" --repo "$REPO" --json statusCheckRollup --jq '
    [.statusCheckRollup[] | (.conclusion // .state // "")] as $c
    | ($c | length) > 0 and all($c[]; . == "SUCCESS" or . == "SKIPPED" or . == "NEUTRAL")'
}

for REPO in $REPOS; do
note "== $REPO"
[ "$DRY_RUN" = true ] || gh label create major-bump --repo "$REPO" --color B60205 --description "Major dependency bump: needs a person" >/dev/null 2>&1 || true

prs=$(gh pr list --repo "$REPO" --author app/dependabot --state open --limit 100 --json number,title --jq '.[] | "\(.number)\t\(.title)"')
[ -z "$prs" ] && { note "No open Dependabot pull requests."; }

while IFS=$'\t' read -r n title; do
  [ -z "${n:-}" ] && continue
  kind=$(bump_kind "$title")
  # A grouped update ("bump the spring-boot group with 3 updates") has no single from/to: it is
  # merged only if none of its bumps is a major — read from the body's table.
  if [ "$kind" = unknown ] && grep -qiE ' group ' <<<"$title"; then
    # A group update has no single from/to: every bump in its body ("Updates `x` from A to B" lines
    # or the table rows) must be patch or minor; none found means it waits for a person.
    kind=unknown
    while read -r pair; do
      k=$(bump_kind " $pair")
      if [ "$k" = major ] || [ "$k" = unknown ]; then kind=major; break; fi
      kind=minor
    done < <(gh pr view "$n" --repo "$REPO" --json body --jq .body \
      | { grep -oE 'Updates `[^`]+` from [^ ]+ to [^ ]+' || true
          grep -E '^\| *\[?`?[A-Za-z@]' | grep -vE '^\| *Package' \
            | awk -F'|' '{gsub(/[ `]/,"",$3); gsub(/[ `]/,"",$4); print "x from " $3 " to " $4}' || true; } \
      | sed -nE 's/.*( from [^ ]+ to [^ ]+).*/\1/p')
  fi
  if [ "$kind" = major ] || [ "$kind" = unknown ]; then
    note "#$n waits for a person ($kind): $title"
    [ "$DRY_RUN" = true ] || gh pr edit "$n" --repo "$REPO" --add-label major-bump >/dev/null || true
    continue
  fi
  # mergeStateStatus is computed lazily: ask until GitHub has it.
  state=UNKNOWN
  for _ in 1 2 3 4 5 6; do
    state=$(gh pr view "$n" --repo "$REPO" --json mergeStateStatus --jq .mergeStateStatus)
    [ "$state" != UNKNOWN ] && break; sleep 5
  done
  case "$state" in
    CLEAN|HAS_HOOKS)
      if [ "$(checks_green "$n")" != true ]; then note "#$n not ready (checks not all green): $title"
      elif [ "$DRY_RUN" = true ]; then note "#$n would be merged ($kind): $title"
      elif gh pr merge "$n" --repo "$REPO" --squash --delete-branch; then note "#$n merged ($kind): $title"
      else note "#$n could not be merged: $title"; fi ;;
    DIRTY) note "#$n has conflicts, left for Dependabot to rebase: $title"
      [ "$DRY_RUN" = true ] || gh pr comment "$n" --repo "$REPO" --body "@dependabot rebase" >/dev/null || true ;;
    *)
      note "#$n not ready ($state): $title"
      if [ "$RERUN" = true ] && [ "$DRY_RUN" != true ]; then
        sha=$(gh pr view "$n" --repo "$REPO" --json headRefOid --jq .headRefOid)
        for run in $(gh run list --repo "$REPO" --commit "$sha" --status failure --json databaseId --jq '.[].databaseId'); do
          gh run rerun "$run" --repo "$REPO" --failed >/dev/null 2>&1 && echo "  re-ran failed jobs of run $run" || true
        done
      fi ;;
  esac
done <<<"$prs"
done

if [ -n "${GITHUB_STEP_SUMMARY:-}" ]; then
  { echo "## Dependabot weekend merge"; for l in "${summary[@]}"; do echo "- $l"; done; } >>"$GITHUB_STEP_SUMMARY"
fi
