#!/usr/bin/env bash
# Every workflow declares a top-level `permissions:` block, so no job ever runs with the repository's
# default token scope (which may be write). Jobs that need more grant it to themselves. Part of the
# secure development lifecycle (least privilege in CI).
set -euo pipefail
dir="${1:-.github/workflows}"
missing=0
for f in "$dir"/*.yml "$dir"/*.yaml; do
  [ -e "$f" ] || continue
  if ! grep -qE '^permissions:' "$f"; then
    echo "::error file=$f::no top-level 'permissions:' block (add 'permissions: contents: read' and grant more per job)"
    missing=$((missing + 1))
  fi
done
if [ "$missing" -gt 0 ]; then
  echo "$missing workflow(s) without a top-level permissions block"
  exit 1
fi
echo "Every workflow declares top-level permissions."
