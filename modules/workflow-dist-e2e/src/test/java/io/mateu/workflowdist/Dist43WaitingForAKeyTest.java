package io.mateu.workflowdist;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.application.usecases.directoryimport.ImportWorkflowDefinitionsFromDirectoryUseCase;
import io.mateu.workflow.crypto.AesGcmVariableCodec;
import io.mateu.workflow.crypto.VariableEncryption;
import io.mateu.workflow.dtos.events.integration.TaskStatus;
import io.mateu.workflow.ddd.DomainEvent;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.domain.ProcessCancellationRequested;
import io.mateu.workflow.dtos.events.integration.ProcessCreationRequested;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import io.mateu.workflow.dtos.events.integration.TaskStatusChanged;
import io.mateu.workflow.dtos.events.integration.TimeoutCheckRequested;
import io.mateu.workflow.infra.in.async.OrchestratorKafkaConsumerConfig;
import io.mateu.workflow.infra.out.async.EventsWaitingForTheirKey;
import io.mateu.workflow.infra.out.persistence.OutboxMessageEntityRepository;
import io.mateu.workflow.application.services.UnreadableProcesses;
import io.mateu.workflow.application.services.VariableProtection;
import io.mateu.workflowdist.support.AbstractDistTest;
import io.mateu.workflowdist.support.ChildPod;
import io.mateu.workflowdist.support.DistInfra;
import io.mateu.workflowdist.support.WorkerStub;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * DIST-43 — what waits for an encryption key that is missing, over a real broker and PostgreSQL: what waits and
 * what does not, what it must not hold up, and what becomes of it when a pod is killed or loses its partition in the middle.
 */
class Dist43WaitingForAKeyTest extends AbstractDistTest {

    private static final byte[] LATER = new byte[32];

    static {
        Arrays.fill(LATER, (byte) 7);
    }

    private static final String SEALED = new VariableEncryption(new AesGcmVariableCodec("later", Map.of("later", LATER))).seal("x");

    /** Topics of its own for each test: the pods of other tests do not take its records. */
    private final String run = UUID.randomUUID().toString().substring(0, 8);
    private final String topic = "up-" + run;

    /** @param keys the keys it has; the first seals */
    private Map<String, Object> pod(String... keys) {
        var props = new HashMap<String, Object>(Map.of(
                "spring.cloud.stream.bindings.consumeUpstream-in-0.destination", topic,
                "spring.cloud.stream.bindings.consumeUpstream-in-0.group", "g-" + run,
                "spring.cloud.stream.bindings.upstream.destination", topic,
                "workflow.encryption.active-key", keys[0]));
        for (var key : keys) {
            props.put("workflow.encryption.keys." + key, key.equals("later") ? Base64.getEncoder().encodeToString(LATER)
                    : Dist35SensitiveVariablesOverKafkaTest.KEY);
        }
        return props;
    }

    private static final String END_AFTER_A = """
            {"id":"end","type":"END","name":"E","preconditionStepId":"a"}""";
    private static final String B_AFTER_A = """
            {"id":"b","type":"ACTION","name":"B","topic":"work","preconditionStepId":"a"},
            {"id":"end","type":"END","name":"E","preconditionStepId":"b"}""";

    /** The tasks each process has asked for, by process and step. */
    private final Map<String, List<TaskExecutionRequested>> tasks = new ConcurrentHashMap<>();

    private List<TaskExecutionRequested> tasksOf(String businessKey, String step) {
        return tasks.getOrDefault(processId(businessKey) + "/" + step, List.of());
    }

    private long asked(String step) {
        return tasks.entrySet().stream().filter(e -> e.getKey().endsWith("/" + step)).mapToLong(e -> e.getValue().size()).sum();
    }

    /** Defines {@code id}, with a step {@code a}; the worker keeps its tasks, and answers each, by its
     * place among those of its process and step, with {@code answers} if any. */
    private void define(ConfigurableApplicationContext pod, String id, String ofA, String others,
                        BiFunction<TaskExecutionRequested, Integer, String> answers) throws Exception {
        var dir = Files.createTempDirectory("dist43");
        Files.writeString(dir.resolve(id + ".json"), """
                {"id":"%s","name":"Dist 43","version":1,"sensitiveVariables":["s"],"steps":[{"id":"start","type":"START","name":"S"},
                 {"id":"a","type":"ACTION","name":"A","topic":"work",%s"preconditionStepId":"start"},%s]}""".formatted(id, ofA, others));
        pod.getBean(ImportWorkflowDefinitionsFromDirectoryUseCase.class).handle(List.of(dir.toString()));
        for (var step : List.of("a", "b")) {
            WorkerStub.on(id, step, (task, n) -> {
                var before = tasks.computeIfAbsent(task.processId() + "/" + step, k -> new CopyOnWriteArrayList<>());
                before.add(task);
                if (answers != null) {
                    publish(answer(task, answers.apply(task, before.indexOf(task) + 1)));
                }
            });
        }
    }

    private static TaskStatusChanged answer(TaskExecutionRequested task, String out) {
        return new TaskStatusChanged(task.taskExecutionId(), TaskStatus.COMPLETED, List.of(new Variable("out", out)),
                task.processId(), false, task.attempt());
    }

    private void startOf(String definition, int count) {
        for (int i = 0; i < count; i++) {
            publish(new ProcessCreationRequested(definition, definition + run + "-" + i,
                    List.of(new Variable("s", "secret"), new Variable("items", "[\"p\",\"q\",\"r\",\"s\"]"))));
        }
        published();
    }

    /** One request at a time: right after the topic is created a refused one would leave a gap, and what follows it is refused too. */
    private final KafkaProducer<String, String> producer = producer();
    private final List<Future<RecordMetadata>> sent = new ArrayList<>();

    private static KafkaProducer<String, String> producer() {
        DistInfra.ensureStarted();
        return new KafkaProducer<>(Map.of("bootstrap.servers", DistInfra.bootstrapServers(),
                "max.in.flight.requests.per.connection", 1), new StringSerializer(), new StringSerializer());
    }

    private synchronized void publish(DomainEvent event) {
        try {
            sent.add(producer.send(new ProducerRecord<>(topic, new ObjectMapper().writerFor(DomainEvent.class).writeValueAsString(event))));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    /** All of it is on the topic. */
    private synchronized void published() {
        producer.flush();
        sent.forEach(record -> assertThat(record).succeedsWithin(Duration.ofSeconds(120)));
        sent.clear();
    }

    @AfterEach
    void nothingLeftForOtherTests() {
        producer.close();
        DistInfra.jdbc().update("DELETE FROM outbox_message_entity WHERE status = 'WaitingForKey'");
    }

    /** The other pods have no keys, and an engine without them refuses to start over a definition that needs them. */
    @AfterAll
    static void noDefinitionThatNeedsAKeyLeftForOtherTests() {
        var jdbc = DistInfra.jdbc();
        jdbc.update("DELETE FROM workflow_definition_version WHERE definition_id LIKE 'dist43-%'");
        jdbc.update("DELETE FROM workflow_definition_entity WHERE id LIKE 'dist43-%'");
    }

    /** Of this test: by their business key, or by the process that has it. */
    private int waiting() {
        return DistInfra.jdbc().queryForObject("SELECT count(*) FROM outbox_message_entity WHERE status = 'WaitingForKey' AND (partition_key LIKE ?"
                + " OR partition_key IN (SELECT id FROM process_entity WHERE business_key LIKE ?))", Integer.class,
                "%" + run + "%", "%" + run + "%");
    }

    private int started(String prefix, String condition) {
        return DistInfra.jdbc().queryForObject("SELECT count(*) FROM process_entity WHERE business_key LIKE ?" + condition,
                Integer.class, prefix + run + "-%");
    }

    private void start(String businessKey, String value) {
        publish(new ProcessCreationRequested("dist-sync-internal", businessKey,
                List.of(new Variable("orderId", "1"), new Variable("s", value))));
    }

    @Test
    void keysNoColumnTakesDoNotStopTheirPartition() {
        DistInfra.createTopics(List.of(topic));
        try (var pod = DistInfra.startOrchestrator(pod("dist"))) {
            var strange = List.of("a\u0000b", "k".repeat(300), "a\ud800b", "");
            for (int partition = 0; partition < 12; partition++) { // the producer spreads them: some of each everywhere
                for (var key : strange) {
                    start(key, "1");
                    start(key, SEALED);
                }
                start("after-" + run + "-" + partition, "1");
                published();
            }
            await().atMost(DEFAULT_TIMEOUT).until(() -> started("after-", " AND status = 'COMPLETED'") == 12);
        }
    }

    /** Its process opens: the answer is lost, as one that is defective, and the process goes on with the good ones. */
    @Test
    void anAnswerThatDoesNotOpenThoughItsProcessDoesHoldsNothing() throws Exception {
        DistInfra.createTopics(List.of(topic));
        DistInfra.ensureWorkerStarted();
        BiFunction<TaskExecutionRequested, Integer, String> never = (task, n) -> SEALED;
        BiFunction<TaskExecutionRequested, Integer, String> theFirstOfA = (task, n) -> n == 1 && task.stepId().equals("a") ? SEALED : "fine";
        try (var pod = DistInfra.startOrchestrator(pod("dist"))) {
            define(pod, "dist43-long", "\"retries\":0,", END_AFTER_A, never);
            define(pod, "dist43-short", "\"timeout\":4000,\"retries\":0,", END_AFTER_A, never);
            define(pod, "dist43-again", "\"timeout\":4000,\"retries\":2,", END_AFTER_A, theFirstOfA);
            define(pod, "dist43-branches", "\"timeout\":8000,\"retries\":2,", """
                    {"id":"b","type":"ACTION","name":"B","topic":"work","timeout":6000,"retries":2,"preconditionStepId":"start"},
                    {"id":"end","type":"END","name":"E","preconditionStepIds":["a","b"]}""", theFirstOfA);
            define(pod, "dist43-items", """
                    "timeout":6000,"retries":2,"forEach":{"items":"items","as":"item","output":"results","outputElement":"out"},""",
                    END_AFTER_A, theFirstOfA);
            for (var definition : List.of("dist43-long", "dist43-short", "dist43-again", "dist43-branches", "dist43-items")) {
                startOf(definition, 3);
            }
            await().atMost(DEFAULT_TIMEOUT).until(() -> started("dist43-long", "") == 3
                    && java.util.stream.IntStream.range(0, 3).allMatch(i -> tasksOf("dist43-long" + run + "-" + i, "a").size() == 1));
            for (int i = 0; i < 3; i++) {
                publish(new ProcessCancellationRequested(null, processId("dist43-long" + run + "-" + i)));
            }
            published();

            await().atMost(DEFAULT_TIMEOUT).until(() -> started("dist43-long", " AND status = 'CANCELLED'") == 3
                    && started("dist43-short", " AND status = 'ERROR'") == 3);
            for (var definition : List.of("dist43-again", "dist43-branches", "dist43-items")) {
                await(definition).atMost(DEFAULT_TIMEOUT).until(() -> started(definition, " AND status = 'COMPLETED'") == 3);
            }
            for (int i = 0; i < 3; i++) {
                assertThat(tasksOf("dist43-again" + run + "-" + i, "a")).hasSize(2);
                assertThat(tasksOf("dist43-branches" + run + "-" + i, "b")).as("its good answer counts").hasSize(1);
                assertThat(tasksOf("dist43-items" + run + "-" + i, "a")).as("only the item that got none is asked again").hasSize(5);
            }
            assertThat(waiting()).isZero();
        }
    }

    /** The key of the process is missing past the deadline of its step, whose answer has come, and then it is back. */
    @Test
    void aProcessWhoseKeyIsMissingNeitherTimesOutNorIsAskedAgain() throws Exception {
        DistInfra.createTopics(List.of(topic));
        DistInfra.ensureWorkerStarted();
        try (var pod = DistInfra.startOrchestrator(pod("later", "dist"))) {
            for (var definition : List.of("dist43-goes-on", "dist43-cancelled")) {
                define(pod, definition, "\"timeout\":15000,\"retries\":2,", B_AFTER_A, null);
                startOf(definition, 3);
            }
            await().atMost(DEFAULT_TIMEOUT).until(() -> asked("a") == 6);
        }
        try (var pod = DistInfra.startOrchestrator(pod("dist"))) {
            for (int i = 0; i < 3; i++) {
                publish(answer(tasksOf("dist43-goes-on" + run + "-" + i, "a").getFirst(), i == 0 ? "fine" : SEALED));
                publish(answer(tasksOf("dist43-cancelled" + run + "-" + i, "a").getFirst(), SEALED));
                publish(new ProcessCancellationRequested(null, processId("dist43-cancelled" + run + "-" + i)));
            }
            published();
            await().atMost(DEFAULT_TIMEOUT).until(() -> waiting() == 9);
            for (int scan = 0; scan < 20; scan++) { // of another pod, that has the key
                for (int i = 0; i < 3; i++) {
                    publish(new TimeoutCheckRequested(processId("dist43-goes-on" + run + "-" + i)));
                }
                published();
                Thread.sleep(1000);
            }
            assertThat(waiting()).as("nothing more, however many the scans").isEqualTo(9);
            assertThat(started("dist43-", " AND status <> 'RUNNING'")).isZero();
        }
        try (var pod = DistInfra.startOrchestrator(pod("later", "dist"))) {
            await().atMost(DEFAULT_TIMEOUT).until(() -> waiting() == 0 && started("dist43-cancelled", " AND status = 'CANCELLED'") == 3);
            for (int i = 0; i < 3; i++) {
                var businessKey = "dist43-goes-on" + run + "-" + i;
                await().atMost(DEFAULT_TIMEOUT).until(() -> tasksOf(businessKey, "b").size() == 1);
                assertThat(tasksOf(businessKey, "a")).hasSize(1);
                assertThat(stepStatuses(businessKey)).containsEntry("a", "COMPLETED");
            }
        }
    }

    /** Killed with part of the answers kept and not all of it committed: the next pod is given them again. */
    @Test
    void aPodKilledWhileItKeepsThemLosesNoneAndRepeatsNone() throws Exception {
        DistInfra.createTopics(List.of(topic));
        DistInfra.ensureWorkerStarted();
        var processes = 400;
        try (var pod = DistInfra.startOrchestrator(pod("later", "dist"))) {
            define(pod, "dist43-kill", "\"retries\":2,", B_AFTER_A, null);
            startOf("dist43-kill", processes);
            await().atMost(Duration.ofSeconds(180)).until(() -> tasks.size() == processes);
        }
        List.copyOf(tasks.values()).forEach(task -> publish(answer(task.getFirst(), "fine")));
        published();
        var child = ChildPod.start(pod("dist"));
        try {
            await().pollInterval(Duration.ofMillis(5)).atMost(Duration.ofSeconds(180)).until(() -> waiting() > 20);
        } finally {
            child.kill();
        }
        assertThat(waiting()).as("in the middle of it").isBetween(21, processes - 1);
        try (var next = DistInfra.startOrchestrator(pod("dist"))) {
            await().atMost(Duration.ofSeconds(180)).until(() -> waiting() == processes);
            Thread.sleep(3000);
            assertThat(waiting()).isEqualTo(processes);
        }
        try (var withTheKey = DistInfra.startOrchestrator(pod("later", "dist"))) {
            await().atMost(Duration.ofSeconds(180)).until(() -> waiting() == 0
                    && tasks.keySet().stream().filter(k -> k.endsWith("/b")).count() == processes);
            Thread.sleep(3000);
        }
        // The relay may send a task twice, but it is the same attempt.
        assertThat(tasks.values()).allSatisfy(ofAStep ->
                assertThat(ofAStep.stream().map(TaskExecutionRequested::taskExecutionId).distinct()).hasSize(1));
        assertThat(tasks.values()).allSatisfy(ofAStep ->
                assertThat(ofAStep.stream().map(TaskExecutionRequested::attempt).distinct()).hasSize(1));
        assertThat(started("dist43-kill", "")).isEqualTo(processes);
    }

    /**
     * A pod that takes too long over a batch loses its partition, and keeps an event that the pod that has it now, with
     * the key, has handled already: it is handled once more later, as any answer delivered twice.
     */
    @Test
    void whatAPodKeepsAfterLosingItsPartitionChangesNothing() throws Exception {
        DistInfra.createTopics(List.of(topic));
        DistInfra.ensureWorkerStarted();
        try (var pod = DistInfra.startOrchestrator(pod("later", "dist"))) {
            define(pod, "dist43-lost", "\"retries\":2,", B_AFTER_A, null);
            startOf("dist43-lost", 1);
            await().atMost(DEFAULT_TIMEOUT).until(() -> asked("a") == 1);
        }
        var slow = pod("dist");
        slow.put("spring.cloud.stream.kafka.binder.configuration.max.poll.interval.ms", "6000");
        var keeping = new CountDownLatch(1);
        var goOn = new CountDownLatch(1);
        var kept = new AtomicInteger();
        try (var a = DistInfra.startOrchestrator(slow)) {
            ReflectionTestUtils.setField(a.getBean(OrchestratorKafkaConsumerConfig.class), "waiting", new EventsWaitingForTheirKey(
                    a.getBean(OutboxMessageEntityRepository.class), a.getBean(JdbcTemplate.class), a.getBean(TransactionTemplate.class),
                    a.getBean(VariableProtection.class), a.getBean(UnreadableProcesses.class)) {
                @Override
                public void add(String source, List<Arrived> events) {
                    keeping.countDown();
                    try {
                        goOn.await(180, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    super.add(source, events);
                    kept.addAndGet(events.size());
                }
            });
            publish(answer(tasksOf("dist43-lost" + run + "-0", "a").getFirst(), "fine"));
            published();
            assertThat(keeping.await(120, TimeUnit.SECONDS)).isTrue();
            try (var b = DistInfra.startOrchestrator(pod("later", "dist"))) {
                await().atMost(DEFAULT_TIMEOUT).until(() -> asked("b") == 1);
                goOn.countDown();
                await().atMost(DEFAULT_TIMEOUT).until(() -> kept.get() > 0);
                await().atMost(DEFAULT_TIMEOUT).until(() -> waiting() == 0);
                Thread.sleep(3000);
                assertThat(asked("a")).isEqualTo(1);
                assertThat(asked("b")).isEqualTo(1);
                assertThat(stepStatuses("dist43-lost" + run + "-0")).containsEntry("a", "COMPLETED");
            }
        } finally {
            goOn.countDown();
        }
    }
}
