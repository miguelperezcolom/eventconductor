#!/bin/bash
# shard.sh <id> <partitions> <active ids> server[:nodes] ... : one shard: fresh database on pg-<id>, its engine nodes, its worker on the load server
source "$(dirname "$0")/lib.sh"; set -e; i=$1; P=$2; active=$3; shift 3; T=${T:-12}
for s in "$@"; do on ${s%:*} 'docker ps -aq --filter name=eng- | xargs -r docker stop -t 20 >/dev/null; docker ps -aq --filter name=eng- | xargs -r docker rm -f >/dev/null' & done; wait
[ -n "${KEEP:-}" ] || on pg-$i "docker rm -fv pg >/dev/null 2>&1; docker run -d --name pg --network host --shm-size 1g -e POSTGRES_DB=eventconductor -e POSTGRES_USER=eventconductor -e POSTGRES_PASSWORD=eventconductor postgres:16 postgres $PGARGS -c listen_addresses=$(priv pg-$i),localhost >/dev/null; until docker exec pg pg_isready -q -h localhost -U eventconductor; do sleep 1; done; sleep 3"
for t in upstream downstream outbox dead-letter; do echo "docker exec kafka /opt/kafka/bin/kafka-topics.sh --bootstrap-server kafka-0:9092 --create --if-not-exists --topic $t-$i --partitions $P --replication-factor 3 >/dev/null"; done | on kafka-0 bash -s
# a group per shard: with the default names every shard is in the same groups, and a restart in one stops them all while Kafka rebalances.
# A new group would start at the oldest message, so it is placed at the end first (this fails, harmlessly, when the group is in use)
for x in orchestrator-outbox:outbox orchestrator-upstream:upstream orchestrator-builtin-workers:downstream worker-group:downstream; do echo "docker exec kafka /opt/kafka/bin/kafka-consumer-groups.sh --bootstrap-server kafka-0:9092 --group ${x%:*}-$i --topic ${x#*:}-$i --reset-offsets --to-latest --execute 2>&1 | grep -c -- '-$i '"; done | on kafka-0 bash -s || true
B=SPRING_CLOUD_STREAM_BINDINGS; F="jdbc:postgresql://fleet:5432/eventconductor_fleet"
cat > env-$i <<X
WORKFLOW_MODE=kafka
WORKFLOW_PERSISTENCE=jpa
DB_URL=jdbc:postgresql://pg-$i:5432/eventconductor
DB_USERNAME=eventconductor
DB_PASSWORD=eventconductor
KAFKA_BROKERS=kafka-0:9092,kafka-1:9092,kafka-2:9092
KAFKA_CONCURRENCY=$T
KAFKA_MIN_PARTITIONS=$P
DB_POOL_SIZE=$((10*T/3))
DEFAULT_STEP_TIMEOUT_MS=600000
WORKFLOW_OUTBOX_RETENTION=24h
JAVA_OPTS=-Xmx3g
WORKFLOW_SHARDING_ENABLED=true
WORKFLOW_SHARDING_SHARD_ID=$i
WORKFLOW_PROJECTION_ENABLED=true
WORKFLOW_PROJECTION_MODE=remote
WORKFLOW_PROJECTION_DATASOURCE_URL=$F
WORKFLOW_PROJECTION_DATASOURCE_USERNAME=eventconductor
WORKFLOW_PROJECTION_DATASOURCE_PASSWORD=eventconductor
WORKFLOW_SHARDING_PLACEMENT_DATASOURCE_URL=$F
WORKFLOW_SHARDING_PLACEMENT_DATASOURCE_USERNAME=eventconductor
WORKFLOW_SHARDING_PLACEMENT_DATASOURCE_PASSWORD=eventconductor
WORKFLOW_SHARDING_REGISTRY_FILE=/shards/active
SPRING_CLOUD_FUNCTION_DEFINITION=consumeOutbox;consumeUpstream;consumeWorkerEvent;consumeMessages
${B}_CONSUMEUPSTREAMIN0_DESTINATION=upstream-$i
${B}_CONSUMEOUTBOXIN0_DESTINATION=outbox-$i
${B}_CONSUMEWORKEREVENTIN0_DESTINATION=downstream-$i
${B}_CONSUMEMESSAGESIN0_DESTINATION=messages
${B}_CONSUMEMESSAGESIN0_GROUP=orchestrator-messages-$i
${B}_CONSUMEOUTBOXIN0_GROUP=orchestrator-outbox-$i
${B}_CONSUMEUPSTREAMIN0_GROUP=orchestrator-upstream-$i
${B}_CONSUMEWORKEREVENTIN0_GROUP=orchestrator-builtin-workers-$i
${B}_UPSTREAM_DESTINATION=upstream-$i
${B}_DOWNSTREAM_DESTINATION=downstream-$i
${B}_OUTBOX_DESTINATION=outbox-$i
${B}_DEADLETTER_DESTINATION=dead-letter-$i
${B}_MESSAGES_DESTINATION=messages
X
first=1
for s in "$@"; do n=${s%:*}; c=1; [[ $s == *:* ]] && c=${s#*:}; rsync -az -e "$S" env-$i root@$(ip $n):/root/env
  for k in $(seq 0 $((c-1))); do cpus=""; [ $c -gt 1 ] && cpus="--cpuset-cpus $((k*4))-$((k*4+3))"
    on $n "mkdir -p /root/shards; echo '$active' | tr , '\n' > /root/shards/active; docker rm -f eng-$k >/dev/null 2>&1; docker run -d --name eng-$k --network host $cpus --env-file /root/env -e SERVER_PORT=$((8080+k)) -v /root/shards:/shards:ro miguelperezcolom/orchestrator-standalone-app:$V >/dev/null; for j in \$(seq 90); do curl -sf localhost:$((8080+k))/actuator/health/readiness >/dev/null && exit 0; sleep 2; done; echo '$n eng-$k did not start'; docker logs --tail 30 eng-$k; exit 1"
  done; done
on load "docker rm -f worker-$i >/dev/null 2>&1; docker run -d --name worker-$i --network host -v /root/bench.jar:/app.jar:ro -e ${B}_UPSTREAM_DESTINATION=upstream-$i -e ${B}_CONSUMEWORKEREVENTIN0_GROUP=worker-group-$i eclipse-temurin:21-jre java -Xmx1g -Dserver.port=0 -Dbench.role=worker -Dbench.shard=$i -Dbench.worker.concurrency=16 -Dbench.worker.think-ms=5 -Dbench.kafka.brokers=kafka-0:9092,kafka-1:9092,kafka-2:9092 -jar /app.jar >/dev/null"
echo "shard $i up: $*"
