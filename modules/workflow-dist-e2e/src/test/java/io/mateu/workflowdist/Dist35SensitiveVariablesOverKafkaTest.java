package io.mateu.workflowdist;

import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.application.usecases.directoryimport.ImportWorkflowDefinitionsFromDirectoryUseCase;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflowdist.support.AbstractDistTest;
import io.mateu.workflowdist.support.DistInfra;
import io.mateu.workflowdist.support.WorkerStub;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;

import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * DIST-35 — sensitive variables over a real broker and PostgreSQL. The orchestrator has a key, the Kafka
 * worker has none: the task on the {@code work} topic carries the card number sealed (read raw off the
 * topic, as anyone with access to the broker would), the worker echoes the sealed value back, and the
 * engine opens it — the process completes with the plaintext, which no table holds.
 */
class Dist35SensitiveVariablesOverKafkaTest extends AbstractDistTest {

    static final String CARD = "4111111111111111";
    static final String KEY = "AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=";
    static ConfigurableApplicationContext orchestrator;

    @BeforeAll
    static void startPods() throws Exception {
        DistInfra.ensureWorkerStarted();
        orchestrator = DistInfra.startOrchestrator(Map.of("workflow.encryption.keys.dist", KEY,
                "workflow.encryption.seal-outbox-topic", "true"));
        // Imported here, not under workflows/: other pods of this suite run without keys and would refuse it.
        var dir = Files.createTempDirectory("dist35");
        try (var in = Dist35SensitiveVariablesOverKafkaTest.class.getResourceAsStream("/dist35/dist-sensitive.json")) {
            Files.copy(in, dir.resolve("dist-sensitive.json"));
        }
        var result = orchestrator.getBean(ImportWorkflowDefinitionsFromDirectoryUseCase.class).handle(List.of(dir.toString()));
        assertThat(result.errors()).isEmpty();
    }

    @AfterAll
    static void stopPods() {
        orchestrator.close();
        // Leave the shared database as other pods (which have no keys) expect it: an engine refuses to start
        // over a stored definition that declares sensitive variables without the keys to protect them.
        var jdbc = DistInfra.jdbc();
        jdbc.update("DELETE FROM workflow_definition_version WHERE definition_id = 'dist-sensitive'");
        jdbc.update("DELETE FROM workflow_definition_entity WHERE id = 'dist-sensitive'");
    }

    @Test
    void theTaskOnTheBrokerCarriesTheCardSealedAndTheProcessStillCompletes() {
        createProcess("dist-sensitive", "dist35-1", new Variable("cardNumber", CARD), new Variable("amount", "120"));
        awaitProcessCompleted("dist35-1");
        var processId = processId("dist35-1");

        // What the Kafka worker (no keys) received is what the broker carried: sealed.
        var task = WorkerStub.receivedFor(processId).getFirst();
        assertThat(task.variables()).anySatisfy(v -> {
            assertThat(v.name()).isEqualTo("cardNumber");
            assertThat(v.value()).startsWith("ec:enc:v1:dist:").doesNotContain(CARD);
        });
        assertThat(task.variables()).contains(new Variable("amount", "120"));

        // Read raw off the topic: the bytes never contain the card number.
        var records = rawRecords("work", processId);
        assertThat(records).isNotEmpty()
                .allSatisfy(record -> assertThat(record).doesNotContain(CARD))
                .anySatisfy(record -> assertThat(record).contains("ec:enc:v1:dist:"));

        // The engine's own events, which travel by the broker too.
        assertThat(rawRecords("outbox", processId)).isNotEmpty()
                .allSatisfy(record -> assertThat(record).doesNotContain(CARD))
                .anySatisfy(record -> assertThat(record).contains("ec:enc:v1:dist:"));

        // The engine opened what the worker echoed back: the process holds the plaintext, the tables do not.
        assertThat(orchestrator.getBean(ProcessRepository.class).findById(processId).orElseThrow().getVariables())
                .contains(new io.mateu.workflow.domain.aggregates.Variable("cardNumber", CARD));
        var jdbc = DistInfra.jdbc();
        assertThat(jdbc.queryForObject("SELECT variables FROM process_entity WHERE id = ?", String.class, processId))
                .contains("ec:enc:v1:dist:").doesNotContain(CARD);
        assertThat(jdbc.queryForList("SELECT variables FROM step_execution_entity WHERE process_id = ?", String.class, processId))
                .allSatisfy(row -> assertThat(String.valueOf(row)).doesNotContain(CARD));
        assertThat(jdbc.queryForList("SELECT payload FROM outbox_message_entity WHERE partition_key = ?", String.class, processId))
                .isNotEmpty().allSatisfy(row -> assertThat(row).doesNotContain(CARD));
    }

    /**
     * A message sealed with a key the engine lacks does not stop those behind it in its partition: it goes to the
     * dead-letter topic as it came, and runs once it is sent again to where it came from with the key in place.
     */
    @Test
    void whatCannotBeOpenedIsParkedAsItCameAndRunsWhenSentAgainWithItsKey() throws Exception {
        var later = new byte[32];
        java.util.Arrays.fill(later, (byte) 7);
        var sealed = new io.mateu.workflow.crypto.VariableEncryption(
                new io.mateu.workflow.crypto.AesGcmVariableCodec("later", Map.of("later", later))).seal(CARD);
        createProcess("dist-sensitive", "dist35-later", new Variable("cardNumber", sealed));
        createProcess("dist-sensitive", "dist35-behind", new Variable("cardNumber", CARD));
        awaitProcessCompleted("dist35-behind");
        var parked = rawRecords("dead-letter", "dist35-later");
        assertThat(parked).hasSize(1).first().asString().contains("ec:enc:v1:later:");
        assertThat(DistInfra.jdbc().queryForObject("SELECT count(*) FROM process_entity WHERE business_key = 'dist35-later'",
                Integer.class)).isZero();

        orchestrator.close();
        orchestrator = DistInfra.startOrchestrator(Map.of(
                "workflow.encryption.seal-outbox-topic", "true",
                "workflow.encryption.keys.dist", KEY,
                "workflow.encryption.keys.later", java.util.Base64.getEncoder().encodeToString(later),
                "workflow.encryption.active-key", "dist"));
        DistInfra.publishRawUpstream(parked.getFirst());
        awaitProcessCompleted("dist35-later");
    }

    /**
     * Two engines on the same topics, one publishing sealed and the other not yet: each reads what the other sent.
     */
    @Test
    void enginesThatPublishInEitherFormShareTheirTopics() {
        try (var notYet = DistInfra.startOrchestrator(Map.of("workflow.encryption.keys.dist", KEY))) {
            for (int i = 0; i < 12; i++) {
                createProcess("dist-sensitive", "dist35-both-" + i, new Variable("cardNumber", CARD));
            }
            for (int i = 0; i < 12; i++) {
                awaitProcessCompleted("dist35-both-" + i);
                assertThat(notYet.getBean(ProcessRepository.class).findById(processId("dist35-both-" + i)).orElseThrow().getVariables())
                        .contains(new io.mateu.workflow.domain.aggregates.Variable("cardNumber", CARD));
            }
        }
    }

    /** With only the engine that does not seal yet: its events are as before, its rows and tasks sealed all the same. */
    @Test
    void withTheOptionOffTheEnginesOwnTopicIsAsInEarlierVersions() {
        orchestrator.close();
        orchestrator = DistInfra.startOrchestrator(Map.of("workflow.encryption.keys.dist", KEY));
        createProcess("dist-sensitive", "dist35-off", new Variable("cardNumber", CARD));
        awaitProcessCompleted("dist35-off");
        var processId = processId("dist35-off");
        assertThat(rawRecords("outbox", processId)).isNotEmpty().noneSatisfy(record -> assertThat(record).contains("ec:enc:"));
        assertThat(rawRecords("work", processId)).isNotEmpty().allSatisfy(record -> assertThat(record).doesNotContain(CARD));
        orchestrator.close();
        orchestrator = DistInfra.startOrchestrator(Map.of("workflow.encryption.keys.dist", KEY,
                "workflow.encryption.seal-outbox-topic", "true"));
    }

    private static List<String> rawRecords(String topic, String processId) {
        var props = Map.<String, Object>of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, DistInfra.bootstrapServers(),
                ConsumerConfig.GROUP_ID_CONFIG, "dist35-" + UUID.randomUUID(),
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest",
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName(),
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        var found = new ArrayList<String>();
        try (var consumer = new KafkaConsumer<String, String>(props)) {
            consumer.subscribe(List.of(topic));
            var deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            while (found.isEmpty() && System.nanoTime() < deadline) {
                for (var record : consumer.poll(Duration.ofMillis(500))) {
                    if (record.value() != null && record.value().contains(processId)) {
                        found.add(record.value());
                    }
                }
            }
        }
        return found;
    }
}
