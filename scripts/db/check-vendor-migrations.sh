#!/usr/bin/env bash
# Every engine schema reaches the same version on every database: the newest migration under
# db/migration/<engine> (PostgreSQL, H2) must have a counterpart under db/vendor/<db>/<engine> for each
# database that has one. A PostgreSQL migration added without its MariaDB/Oracle twin fails here, before
# the schema-parity tests on real databases would. Two migrations with the same version in one folder (two
# PRs that each took the next number) fail here too: Flyway refuses to migrate at all. Run from the
# repository root.
set -euo pipefail
status=0
newest() { # newest major version among V<n>__*.sql / V<n>_<m>__*.sql / V<n>__*.java in a folder
  find "$1" -maxdepth 1 -type f \( -name 'V*__*.sql' -o -name 'V*__*.java' \) -exec basename {} \; \
    | sed -E 's/^V([0-9]+).*/\1/' | sort -n | tail -1
}
duplicates() { # versions (V<version>__) that more than one migration in a folder claims
  find "$1" -maxdepth 1 -type f \( -name 'V*__*.sql' -o -name 'V*__*.java' \) -exec basename {} \; \
    | sed -E 's/^V([0-9_.]+)__.*/\1/' | sort | uniq -d
}
check_duplicates() {
  local d
  for d in $(duplicates "$1"); do
    echo "::error::$1: more than one migration is V$d — renumber the later one"
    status=1
  done
}
while IFS= read -r dir; do
  engine=$(basename "$dir")
  check_duplicates "$dir"
  module=${dir%%/src/main/resources/*}
  pg=$(newest "$dir")
  for vendor_dir in "$module"/src/main/resources/db/vendor/*/"$engine"; do
    [ -d "$vendor_dir" ] || continue
    vendor=$(basename "$(dirname "$vendor_dir")")
    check_duplicates "$vendor_dir"
    v=$(newest "$vendor_dir")
    if [ "$v" != "$pg" ]; then
      echo "::error::$module $engine: PostgreSQL is at V$pg, $vendor at V$v — write the $vendor migration too"
      status=1
    else
      echo "ok  $module $engine: V$pg on postgresql and $vendor"
    fi
  done
done < <(find modules apps -path '*/src/main/resources/db/migration/*' -type d -not -path '*/target/*' | sort)
exit $status
