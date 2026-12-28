package io.mateu.workflow.worker.kafka;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.ddd.DomainEvent;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.kafka.test.EmbeddedKafkaKraftBroker;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * How much a worker that goes away leaves to be done again. Each worker is a process of its own, and its tasks are
 * waiting before it starts, so one poll takes several: a killed one repeats the task it was running, not those of the
 * poll it had finished; one that is stopped, or shares its partitions with another, repeats none.
 */
class WorkerKafkaKilledMidPollTest {

    static EmbeddedKafkaKraftBroker broker;

    @TempDir Path directory;
    final List<Process> processes = new ArrayList<>();
    String topic;

    @BeforeAll
    static void startBroker() {
        broker = new EmbeddedKafkaKraftBroker(1, 1, "upstream");
        broker.afterPropertiesSet();
    }

    @AfterAll
    static void stopBroker() {
        broker.destroy();
    }

    @BeforeEach
    void createTopic() throws Exception {
        topic = "tasks-" + UUID.randomUUID();
        try (var admin = AdminClient.create(Map.of("bootstrap.servers", broker.getBrokersAsString()))) {
            admin.createTopics(List.of(new NewTopic(topic, 2, (short) 1))).all().get(30, TimeUnit.SECONDS);
        }
    }

    @AfterEach
    void killProcesses() {
        processes.forEach(Process::destroyForcibly);
    }

    private Process worker(String name) throws IOException {
        var java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        var classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        var process = new ProcessBuilder(java, "-Xmx256m", "-cp", classpath, WorkerInItsOwnProcess.class.getName(), name,
                runs().toString(),
                "--spring.application.name=" + topic,
                "--spring.cloud.stream.kafka.binder.brokers=" + broker.getBrokersAsString(),
                "--spring.cloud.stream.kafka.binder.configuration.auto.offset.reset=earliest",
                "--spring.cloud.stream.kafka.binder.configuration.session.timeout.ms=6000",
                "--spring.cloud.stream.kafka.binder.configuration.heartbeat.interval.ms=1000",
                "--spring.cloud.stream.bindings.consumeWorkerEvent-in-0.destination=" + topic,
                "--spring.cloud.stream.bindings.consumeWorkerEvent-in-0.consumer.concurrency=2")
                .redirectErrorStream(true).redirectOutput(directory.resolve(name + ".log").toFile()).start();
        processes.add(process);
        return process;
    }

    private Path runs() {
        return directory.resolve("runs");
    }

    private List<String> lines() {
        try {
            return Files.exists(runs()) ? Files.readAllLines(runs()) : List.of();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private long count(String what) {
        return lines().stream().filter(line -> line.endsWith(" " + what)).count();
    }

    private void send(int partition, String id, int millis) throws Exception {
        var task = new TaskExecutionRequested(id, "p-" + id, "wf", "step", "work@1",
                List.of(new Variable("id", id), new Variable("millis", String.valueOf(millis))));
        try (var producer = new KafkaProducer<byte[], byte[]>(Map.of("bootstrap.servers", broker.getBrokersAsString(),
                "key.serializer", ByteArraySerializer.class, "value.serializer", ByteArraySerializer.class))) {
            producer.send(new ProducerRecord<>(topic, partition, null, new ObjectMapper().findAndRegisterModules()
                    .writerFor(DomainEvent.class).writeValueAsBytes(task))).get(30, TimeUnit.SECONDS);
        }
    }

    private List<Integer> doneMoreThanOnce(int tasks) {
        return IntStream.range(0, tasks).filter(i -> count("end t" + i) > 1).boxed().toList();
    }

    private void awaitDone(int tasks) {
        await().atMost(Duration.ofSeconds(120)).until(() -> IntStream.range(0, tasks).allMatch(i -> count("end t" + i) > 0));
    }

    @Test
    void aKilledWorkerRepeatsTheTaskItWasRunningAndNoneItHadFinished() throws Exception {
        for (int i = 0; i < 8; i++) {
            send(0, "t" + i, i == 5 ? 15_000 : 1);
        }
        var killed = worker("first");
        await().atMost(Duration.ofSeconds(90)).until(() -> count("start t5") == 1);
        assertThat(count("end t4")).isEqualTo(1);
        killed.destroyForcibly().waitFor();

        worker("second");
        awaitDone(8);

        assertThat(doneMoreThanOnce(8)).as("finished before the kill, and done again").isEmpty();
        assertThat(count("start t5")).as("the one it was running").isEqualTo(2);
    }

    @Test
    void aStoppedWorkerAndARebalanceRepeatNothing() throws Exception {
        for (int i = 0; i < 24; i++) {
            send(i % 2, "t" + i, 500);
        }
        var first = worker("first");
        await().atMost(Duration.ofSeconds(90)).until(() -> count("end t1") == 1);
        worker("second"); // takes a partition, or both once the first one leaves
        await().atMost(Duration.ofSeconds(90)).until(() -> count("up") == 2);
        first.destroy(); // asks it to stop
        assertThat(first.waitFor(60, TimeUnit.SECONDS)).isTrue();
        awaitDone(24);

        assertThat(doneMoreThanOnce(24)).isEmpty();
        assertThat(lines().stream().filter(line -> line.contains(" start "))).as("nothing cut in the middle").hasSize(24);
    }
}
