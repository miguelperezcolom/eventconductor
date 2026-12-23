#!/usr/bin/env bash
# mvn-cached.sh — run Maven WITH the test-result cache (TEST-CACHE.md). A plain `mvn` never uses it.
#
#   scripts/mvn-cached.sh verify                 # like `mvn verify`, but modules whose inputs did not change are
#                                                # restored from the cache instead of compiled and tested again
#   scripts/mvn-cached.sh -pl modules/shared verify
#   TEST_CACHE_DIR=/tmp/ec-cache scripts/mvn-cached.sh verify     # another local cache directory
#
# What it adds to the Maven command line:
#   -Dmaven.build.cache.enabled=true             the cache is off unless a build asks (.mvn/maven-build-cache-config.xml)
#   -Dmaven.build.cache.location=<dir>/<part>    <part> names OS, architecture, JDK and Maven version: they are not in the
#                                                extension's own key, so builds with different ones never share entries
# CI sets these environment variables as well (.github/actions/test-cache); nobody needs them locally:
#   TEST_CACHE_REMOTE_URL    the VM's shared cache (read; written only when TEST_CACHE_SAVE=true)
#   TEST_CACHE_SAVE          true|false (default true locally: your own cache)
#   TEST_CACHE_LOOKUP        true|false (false: run everything but still store the results — main does this)
#   TEST_CACHE_LOG           where the Maven output is copied (default: a temporary file); the summary is read from it
#
# At the end it prints which modules were restored from the cache, so a reader never has to guess
# ("Restored from the test-result cache: …"; "0 modules" means everything ran).
set -euo pipefail

root=$(cd "$(dirname "$0")/.." && pwd)
mvn_cmd=${MVN:-mvn}

sanitize() { tr -c 'A-Za-z0-9._\n-' '_' | tr -d '\n'; }
jdk=$(java -XshowSettings:properties -version 2>&1 \
  | sed -n -e 's/^ *java\.vm\.vendor = //p' -e 's/^ *java\.runtime\.version = //p' | paste -sd- - | sanitize)
mvn_version=$("$mvn_cmd" -v -q 2>/dev/null | sed -n 's/^Apache Maven \([^ ]*\).*/\1/p' | head -1 | sanitize)
partition="$(uname -s | sanitize)-$(uname -m | sanitize)-${jdk:-unknown-jdk}-mvn${mvn_version:-unknown}"

cache_dir=${TEST_CACHE_DIR:-$HOME/.m2/build-cache/eventconductor}
args=(-Dmaven.build.cache.enabled=true "-Dmaven.build.cache.location=$cache_dir/$partition")

if [ -n "${TEST_CACHE_REMOTE_URL:-}" ]; then
  args+=(-Dmaven.build.cache.remote.enabled=true "-Dmaven.build.cache.remote.url=${TEST_CACHE_REMOTE_URL%/}/eventconductor/$partition")
  if [ "${TEST_CACHE_SAVE:-false}" = true ]; then args+=(-Dmaven.build.cache.remote.save.enabled=true); fi
fi
if [ "${TEST_CACHE_SAVE:-true}" != true ]; then args+=(-Dmaven.build.cache.skipSave=true); fi
if [ "${TEST_CACHE_LOOKUP:-true}" != true ]; then args+=(-Dmaven.build.cache.skipCache=true); fi

log=${TEST_CACHE_LOG:-$(mktemp -t mvn-cached.XXXXXX)}
echo "test-result cache: partition $partition"
echo "test-result cache: $mvn_cmd ${args[*]} $*"
set +e
(cd "$root" && "$mvn_cmd" "${args[@]}" "$@") 2>&1 | tee "$log"
status=${PIPESTATUS[0]}
set -e

"$root/scripts/test-cache-summary.sh" "$log" || true
exit "$status"
