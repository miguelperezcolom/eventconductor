#!/usr/bin/env bash
# Builds what the campaign runs: the engine jars from this checkout and five local images.
#   MAVEN_REPO=~/.m2-chaos modules/workflow-chaos/campaign/build.sh
set -euo pipefail
cd "$(dirname "$0")/../../.."
REPO_OPT=${MAVEN_REPO:+-Dmaven.repo.local=$MAVEN_REPO/repository}
CHAOS=modules/workflow-chaos
mvn -B -q -ntp $REPO_OPT -Djacoco.skip=true -DskipTests install \
  -pl apps/orchestrator-standalone-app,apps/worker-standalone-app,modules/worker-http,modules/worker-events,modules/worker-embedded,modules/worker-remote,modules/worker-grpc-server -am
for m in engine-app java-worker extras; do
  mvn -B -q -ntp $REPO_OPT -DskipTests -f $CHAOS/$m/pom.xml clean package
done
# The gRPC door for the standalone orchestrator (LOADER_PATH): only the jars its image does not already hold.
STANDALONE=$(ls apps/orchestrator-standalone-app/target/*.jar | grep -v original | head -1)
HELD=$(unzip -Z1 "$STANDALONE" | sed -n 's#^BOOT-INF/lib/##p' | sed -E 's/-[0-9][^-]*(-[A-Za-z]+)?\.jar$//' | sort -u)
for f in $CHAOS/extras/target/libs/grpc/*.jar; do
  b=$(basename "$f" | sed -E 's/-[0-9][^-]*(-[A-Za-z]+)?\.jar$//')
  if grep -qx "$b" <<<"$HELD"; then rm "$f"; fi
done
docker build -q -t ec-chaos-orchestrator:local -f apps/orchestrator-standalone-app/Dockerfile.runtime apps/orchestrator-standalone-app
docker build -q -t ec-chaos-testworker:local -f apps/worker-standalone-app/Dockerfile.ci apps/worker-standalone-app
docker build -q -t ec-chaos-engine:local -f $CHAOS/docker/engine.Dockerfile $CHAOS
docker build -q -t ec-chaos-java-worker:local -f $CHAOS/docker/java-worker.Dockerfile $CHAOS
docker build -q -t ec-chaos-py:local -f $CHAOS/docker/py.Dockerfile .
