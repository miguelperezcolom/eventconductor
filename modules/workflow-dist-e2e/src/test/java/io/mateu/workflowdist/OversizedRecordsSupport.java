package io.mateu.workflowdist;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.application.usecases.directoryimport.ImportWorkflowDefinitionsFromDirectoryUseCase;
import io.mateu.workflow.ddd.DomainEvent;
import io.mateu.workflowdist.support.AbstractDistTest;
import io.mateu.workflowdist.support.DistInfra;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.awaitility.Awaitility;
import org.springframework.context.ConfigurableApplicationContext;

import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** What the tests of oversized and refused records share: importing their definitions, a producer of their own and the dead letters. */
abstract class OversizedRecordsSupport extends AbstractDistTest {

    static final Duration PATIENCE = Duration.ofSeconds(120);

    static void importDefinitions(ConfigurableApplicationContext pod, String... names) throws Exception {
        var dir = Files.createTempDirectory("oversized");
        for (var name : names) {
            try (var in = OversizedRecordsSupport.class.getResourceAsStream("/oversized/" + name + ".json")) {
                Files.copy(in, dir.resolve(name + ".json"));
            }
        }
        var result = pod.getBean(ImportWorkflowDefinitionsFromDirectoryUseCase.class).handle(List.of(dir.toString()));
        if (!result.errors().isEmpty()) {
            throw new IllegalStateException(String.valueOf(result.errors()));
        }
    }

    static KafkaProducer<String, String> producer(Map<String, Object> extra) {
        var props = new HashMap<String, Object>();
        props.put("bootstrap.servers", DistInfra.kafkaBootstrapServers());
        props.put("key.serializer", StringSerializer.class.getName());
        props.put("value.serializer", StringSerializer.class.getName());
        props.putAll(extra);
        return new KafkaProducer<>(props);
    }

    static String json(DomainEvent event) {
        try {
            return new ObjectMapper().writerFor(DomainEvent.class).writeValueAsString(event);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Waits for all of them; on time-out returns what each one is at. */
    Map<String, String> statusesAfterWaiting(List<String> businessKeys, Duration patience) {
        try {
            Awaitility.await().atMost(patience).pollInterval(Duration.ofMillis(500)).until(() ->
                    businessKeys.stream().allMatch(k -> processStatus(k).filter("COMPLETED"::equals).isPresent()));
        } catch (org.awaitility.core.ConditionTimeoutException stuck) {
            // reported by the caller's assertion
        }
        var statuses = new TreeMap<String, String>();
        businessKeys.forEach(k -> statuses.put(k, processStatus(k).orElse("(never created)")));
        return statuses;
    }

    static List<String> deadLetters() {
        var props = new HashMap<String, Object>();
        props.put("bootstrap.servers", DistInfra.kafkaBootstrapServers());
        props.put("key.deserializer", ByteArrayDeserializer.class.getName());
        props.put("value.deserializer", ByteArrayDeserializer.class.getName());
        var found = new ArrayList<String>();
        try (var consumer = new KafkaConsumer<byte[], byte[]>(props)) {
            var parts = consumer.partitionsFor("dead-letter", Duration.ofSeconds(10));
            if (parts == null || parts.isEmpty()) {
                return found;
            }
            var assignment = parts.stream().map(i -> new TopicPartition(i.topic(), i.partition())).toList();
            consumer.assign(assignment);
            consumer.seekToBeginning(assignment);
            for (int i = 0; i < 4; i++) {
                consumer.poll(Duration.ofSeconds(1)).forEach(r -> found.add(new String(r.value())));
            }
        }
        return found;
    }
}
