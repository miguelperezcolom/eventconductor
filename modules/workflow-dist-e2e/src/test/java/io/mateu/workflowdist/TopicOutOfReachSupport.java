package io.mateu.workflowdist;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.ddd.DomainEvent;
import io.mateu.workflow.dtos.events.integration.ProcessCreationRequested;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import io.mateu.workflow.dtos.events.integration.TaskStatus;
import io.mateu.workflow.dtos.events.integration.TaskStatusChanged;
import io.mateu.workflowdist.support.DistInfra;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.acl.AccessControlEntry;
import org.apache.kafka.common.acl.AclBinding;
import org.apache.kafka.common.acl.AclOperation;
import org.apache.kafka.common.acl.AclPermissionType;
import org.apache.kafka.common.resource.PatternType;
import org.apache.kafka.common.resource.ResourcePattern;
import org.apache.kafka.common.resource.ResourceType;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A broker where topics are created by its administrators (no automatic creation, ACLs), as in most companies. One
 * definition names a topic that is not there, another one a topic the engine may not write to. What cannot be
 * delivered fails its own step and does not hold up the other processes.
 */
abstract class TopicOutOfReachSupport extends OversizedRecordsSupport {

    static KafkaContainer kafka;
    static ConfigurableApplicationContext pod;
    static KafkaProducer<String, String> toUpstream;
    static volatile boolean running = true;

    @BeforeAll
    static void start() throws Exception {
        DistInfra.ensureStarted();
        kafka = new KafkaContainer(DockerImageName.parse("apache/kafka-native:3.8.0"))
                .withEnv("KAFKA_AUTO_CREATE_TOPICS_ENABLE", "false")
                .withEnv("KAFKA_AUTHORIZER_CLASS_NAME", "org.apache.kafka.metadata.authorizer.StandardAuthorizer")
                .withEnv("KAFKA_ALLOW_EVERYONE_IF_NO_ACL_FOUND", "true");
        kafka.start();
        try (var admin = AdminClient.create(Map.of("bootstrap.servers", kafka.getBootstrapServers()))) {
            admin.createTopics(Stream.of("upstream", "downstream", "outbox", "work", "dead-letter", "http-calls",
                    "event-publications", "dist-forbidden").map(t -> new NewTopic(t, 6, (short) 1)).toList()).all().get();
            admin.createAcls(List.of(new AclBinding(new ResourcePattern(ResourceType.TOPIC, "dist-forbidden", PatternType.LITERAL),
                    new AccessControlEntry("User:ANONYMOUS", "*", AclOperation.WRITE, AclPermissionType.DENY)))).all().get();
        }
        running = true;
        toUpstream = producer(Map.of("bootstrap.servers", kafka.getBootstrapServers()));
        startWorker();
        pod = DistInfra.startOrchestrator(Map.of(
                "spring.cloud.stream.kafka.binder.brokers", kafka.getBootstrapServers(),
                "spring.cloud.stream.kafka.binder.auto-create-topics", "false",
                "workflow.events.destinations.nowhere.topic", "dist-missing-events"));
    }

    @AfterAll
    static void stop() {
        running = false;
        toUpstream.close(Duration.ofSeconds(2));
        pod.close();
        kafka.stop();
    }

    private static void startWorker() {
        var worker = new Thread(() -> {
            var json = new ObjectMapper();
            try (var consumer = new KafkaConsumer<String, String>(Map.of("bootstrap.servers", kafka.getBootstrapServers(),
                    "group.id", "dist-worker", "auto.offset.reset", "earliest",
                    "key.deserializer", "org.apache.kafka.common.serialization.StringDeserializer",
                    "value.deserializer", "org.apache.kafka.common.serialization.StringDeserializer"))) {
                consumer.subscribe(List.of("work"));
                while (running) {
                    for (var record : consumer.poll(Duration.ofMillis(200))) {
                        if (json.readValue(record.value(), DomainEvent.class) instanceof TaskExecutionRequested task) {
                            toUpstream.send(new ProducerRecord<>("upstream", task.processId(), json(new TaskStatusChanged(task.taskExecutionId(),
                                    TaskStatus.COMPLETED, task.variables(), task.processId(), false, task.attempt(), null, false, null, null))));
                        }
                    }
                }
            } catch (Exception e) {
                e.printStackTrace();
            }
        }, "dist-worker");
        worker.setDaemon(true);
        worker.start();
    }

    static void create(String definition, String key) {
        toUpstream.send(new ProducerRecord<>("upstream", json(new ProcessCreationRequested(definition, key, List.of()))));
        toUpstream.flush();
    }

    Map<String, String> others(String name) {
        var keys = IntStream.range(0, 24).mapToObj(i -> "dist-reach-" + name + "-" + i).toList();
        keys.forEach(k -> create("dist-sequential-3", k));
        return statusesAfterWaiting(keys, PATIENCE);
    }

    void oneOutOfReach(String definition) {
        var bad = definition + "-1";
        create(definition, bad);
        org.awaitility.Awaitility.await().atMost(PATIENCE).until(() -> "PENDING".equals(stepStatuses(bad).get("s1")) || processStatus(bad).filter("ERROR"::equals).isPresent());
        var statuses = others(definition);
        System.out.println("[dist] " + definition + ": its process " + processStatus(bad) + " " + stepStatuses(bad) + "; the others "
                + statuses.values().stream().collect(java.util.stream.Collectors.groupingBy(s -> s, java.util.stream.Collectors.counting()))
                + "; outbox not sent " + pendingOutboxMessages());
        assertThat(statuses.values()).as("healthy processes, 120 s after the one that cannot be delivered").containsOnly("COMPLETED");
        org.awaitility.Awaitility.await("the process whose task cannot be delivered fails").atMost(java.time.Duration.ofSeconds(30))
                .until(() -> processStatus(bad).filter("ERROR"::equals).isPresent());
    }

    static void createTopic(String topic) throws Exception {
        try (var admin = AdminClient.create(Map.of("bootstrap.servers", kafka.getBootstrapServers()))) {
            admin.createTopics(List.of(new NewTopic(topic, 1, (short) 1))).all().get();
        }
    }

    static long recordsIn(String topic) throws Exception {
        try (var admin = AdminClient.create(Map.of("bootstrap.servers", kafka.getBootstrapServers()))) {
            var partition = new org.apache.kafka.common.TopicPartition(topic, 0);
            return admin.listOffsets(Map.of(partition, org.apache.kafka.clients.admin.OffsetSpec.latest())).partitionResult(partition).get().offset();
        }
    }
}
