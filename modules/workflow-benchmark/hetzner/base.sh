#!/bin/bash
# base.sh <partitions>: 3 Kafka brokers (RF 3), the fleet database, the projector; the load server gets the benchmark jar
source "$(dirname "$0")/lib.sh"; set -e; P=$1
for i in 0 1 2; do on kafka-$i "docker rm -fv kafka >/dev/null 2>&1; docker run -d --name kafka --network host --ulimit nofile=200000 -e KAFKA_NODE_ID=$i -e KAFKA_PROCESS_ROLES=broker,controller \
  -e KAFKA_LISTENERS=PLAINTEXT://$(priv kafka-$i):9092,CONTROLLER://$(priv kafka-$i):9093 -e KAFKA_ADVERTISED_LISTENERS=PLAINTEXT://$(priv kafka-$i):9092 \
  -e KAFKA_LISTENER_SECURITY_PROTOCOL_MAP=CONTROLLER:PLAINTEXT,PLAINTEXT:PLAINTEXT -e KAFKA_CONTROLLER_LISTENER_NAMES=CONTROLLER -e KAFKA_INTER_BROKER_LISTENER_NAME=PLAINTEXT \
  -e KAFKA_CONTROLLER_QUORUM_VOTERS=0@$(priv kafka-0):9093,1@$(priv kafka-1):9093,2@$(priv kafka-2):9093 -e KAFKA_DEFAULT_REPLICATION_FACTOR=3 -e KAFKA_MIN_INSYNC_REPLICAS=2 \
  -e KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR=3 -e KAFKA_TRANSACTION_STATE_LOG_REPLICATION_FACTOR=3 -e KAFKA_TRANSACTION_STATE_LOG_MIN_ISR=2 -e KAFKA_GROUP_INITIAL_REBALANCE_DELAY_MS=0 \
  -e KAFKA_NUM_PARTITIONS=$P -e KAFKA_HEAP_OPTS='-Xms4g -Xmx4g' -e CLUSTER_ID=ec-stress-cluster-0001 apache/kafka:3.9.0" >/dev/null & done; wait
on fleet "docker rm -fv pg projector >/dev/null 2>&1; docker run -d --name pg --network host -e POSTGRES_DB=eventconductor_fleet -e POSTGRES_USER=eventconductor -e POSTGRES_PASSWORD=eventconductor postgres:16 postgres $PGARGS -c listen_addresses=$(priv fleet),localhost" >/dev/null
sleep 15; K="/opt/kafka/bin/kafka-topics.sh --bootstrap-server kafka-0:9092"
on kafka-0 "docker exec kafka $K --create --if-not-exists --topic process-index --partitions 12 --replication-factor 3 --config cleanup.policy=compact --config min.cleanable.dirty.ratio=0.1; docker exec kafka $K --create --if-not-exists --topic messages --partitions 12 --replication-factor 3"
on fleet "docker run -d --name projector --network host -e SERVER_PORT=8095 -e DB_URL=jdbc:postgresql://fleet:5432/eventconductor_fleet -e DB_USERNAME=eventconductor -e DB_PASSWORD=eventconductor -e DB_POOL_SIZE=16 -e KAFKA_BROKERS=kafka-0:9092,kafka-1:9092,kafka-2:9092 -e PROJECTION_TOPIC=process-index -e PROJECTION_GROUP=process-index-projector -e JAVA_OPTS=-Xmx2g miguelperezcolom/projector-standalone-app:$V" >/dev/null
rsync -az -e "$S" ../target/workflow-benchmark-1.0-SNAPSHOT-runnable.jar root@$(ip load):/root/bench.jar; rsync -az -e "$S" mide.py root@$(ip load):/root/
on load "docker pull -q eclipse-temurin:21-jre >/dev/null; command -v psql >/dev/null || (apt-get -qq update && apt-get -qq install -y postgresql-client) >/dev/null"; echo "base up"
