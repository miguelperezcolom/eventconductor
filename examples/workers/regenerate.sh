#!/usr/bin/env sh
# Regenerates every example worker from contract/reservar-habitacion.ectask.yaml with the Maven goal — the
# same generator the IDEs and the console use. Generated files are rewritten; the starter files (handlers,
# tests, build files) hold the examples' own code and are kept. Run from anywhere, after `mvn install` of
# the EventConductor repository (the goal and worker-api come from the local repository).
set -eu
cd "$(dirname "$0")"
GOAL="io.mateu.workflow:workflow-maven-plugin:1.0-SNAPSHOT:generate-worker"
gen() {
  target=$1; dir=$2; shift 2
  mvn -q -B "$GOAL" \
    -Deventconductor.worker.contract=contract/reservar-habitacion.ectask.yaml \
    -Deventconductor.worker.workflow=contract/book-a-room.ec.yaml \
    -Deventconductor.worker.target="$target" \
    -Deventconductor.worker.outputDirectory="$dir" \
    -Deventconductor.worker.groupId=com.example.workers \
    -Deventconductor.worker.artifactId="rooms-$dir" \
    -Deventconductor.worker.package=com.example.rooms \
    -Deventconductor.worker.ecVersion=1.0-SNAPSHOT "$@"
}
gen spring-module spring-module
gen spring-service spring-service
gen java-http java-http
gen quarkus quarkus
gen micronaut micronaut
gen java-embedded java-embedded
gen java-kafka java-kafka
gen python python -Deventconductor.worker.sdk=../../../sdks/python/eventconductor-worker
gen typescript typescript -Deventconductor.worker.sdk=file:../../../sdks/typescript/eventconductor-worker
