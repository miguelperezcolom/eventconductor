#!/usr/bin/env bash
# Downloads what the Maven jobs of every workflow need into the local repository, for warm-maven-cache.yml to share.
# Something missing here breaks nothing: the job that needs it downloads it, every time. Extra arguments go to mvn.
set -euo pipefail
cd "$(dirname "$0")/../.."

mvn -B -ntp -DskipTests -Djacoco.skip=true -Pdb-tests,ui-e2e,dist-e2e,benchmark install "$@"
# surefire looks for its JUnit provider only when there is a test to run
mvn -B -ntp -Djacoco.skip=true -pl modules/shared -Dtest=DerivedIdsTest test "$@"
# the examples have a parent of their own, with its own versions: their tests too, as CI runs them
for project in examples/*/pom.xml; do
  mvn -B -ntp -f "$project" verify "$@" || echo "::warning::$project is only in part in the shared Maven repository"
done
mvn -B -ntp -f demo/pom.xml -DskipTests package "$@" || echo "::warning::demo is only in part in the shared Maven repository"
