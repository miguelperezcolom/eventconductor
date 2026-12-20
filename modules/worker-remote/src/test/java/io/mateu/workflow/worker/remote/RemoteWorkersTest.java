package io.mateu.workflow.worker.remote;

import io.mateu.workflow.worker.api.TaskRegistration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/** A remote worker built without Spring: configuration keys bound by hand, then served against the fake engine. */
class RemoteWorkersTest {

    public record In(String name) {
    }

    public record Out(String greeting) {
    }

    FakeEngine engine;
    RemoteWorker worker;

    @AfterEach
    void stop() {
        if (worker != null) {
            worker.stop();
        }
        if (engine != null) {
            engine.close();
        }
    }

    /** The fake engine hands out tasks of step "step". */
    static TaskRegistration<In, Out> sayHello() {
        return new TaskRegistration<>("step", 1, "greetings", In.class, Out.class,
                (in, ctx) -> new Out("Hola, " + in.name()));
    }

    @Test
    void servesTasksWithTheSettingsOfAPropertiesFile() {
        engine = new FakeEngine().start();
        var config = new LinkedHashMap<String, Object>();
        config.put("eventconductor.worker.remote.url", engine.url());
        config.put("eventconductor.worker.remote.api-key", "key");
        config.put("eventconductor.worker.remote.headers.X-Taller-Web", "web");
        config.put("eventconductor.worker.remote.topics", "greetings");
        config.put("eventconductor.worker.remote.wait", "500ms");
        config.put("spring.application.name", "ignored");

        worker = RemoteWorkers.builder().config(config).registrations(List.of(sayHello())).build();
        worker.start();
        var task = engine.enqueue("greetings", Map.of("name", "Ana"));

        await().atMost(Duration.ofSeconds(5)).until(() -> engine.completed.containsKey(task.id));
        assertThat(engine.completed.get(task.id).path("variables").path("greeting").asText()).isEqualTo("Hola, Ana");
        assertThat(engine.requests).allSatisfy(r -> {
            assertThat(r.header("X-Api-Key")).isEqualTo("key");
            assertThat(r.header("X-Taller-Web")).isEqualTo("web");
        });
    }

    @Test
    void bindsKebabCamelAndEnvironmentKeysWithOrWithoutThePrefix() {
        var properties = new RemoteWorkerProperties();
        var strict = RemoteWorkers.bind(Map.of(
                "EVENTCONDUCTOR_WORKER_REMOTE_URL", "http://engine:8080",
                "eventconductor.worker.remote.apiKey", "k",
                "api-key-header", "X-Key",
                "eventconductor.worker.remote.heartbeat-interval", "PT5S",
                "eventconductor.worker.remote.lease", "2m",
                "concurrency", "8",
                "eventconductor.worker.remote.grpc.target", "engine:9095",
                "eventconductor.worker.strict", "true",
                "URL", "http://someone-else",
                "eventconductor.worker.kafka.topics", "not-ours"), properties, false);

        assertThat(properties.getUrl()).isEqualTo("http://engine:8080");
        assertThat(properties.getApiKey()).isEqualTo("k");
        assertThat(properties.getApiKeyHeader()).isEqualTo("X-Key");
        assertThat(properties.getHeartbeatInterval()).isEqualTo(Duration.ofSeconds(5));
        assertThat(properties.getLease()).isEqualTo(Duration.ofMinutes(2));
        assertThat(properties.getConcurrency()).isEqualTo(8);
        assertThat(properties.getGrpc().getTarget()).isEqualTo("engine:9095");
        assertThat(properties.getTopics()).isEmpty();
        assertThat(strict).isTrue();
    }

    @Test
    void topicsAsAListOrIndexed() {
        var listed = new RemoteWorkerProperties();
        RemoteWorkers.bind(Map.of("eventconductor.worker.remote.topics", "a, b,,c"), listed, false);
        assertThat(listed.getTopics()).containsExactly("a", "b", "c");

        var indexed = new RemoteWorkerProperties();
        RemoteWorkers.bind(Map.of("eventconductor.worker.remote.topics[1]", "y",
                "eventconductor.worker.remote.topics[0]", "x"), indexed, false);
        assertThat(indexed.getTopics()).containsExactly("x", "y");
    }

    @Test
    void durationsInEveryUsualForm() {
        assertThat(RemoteWorkers.duration("250")).isEqualTo(Duration.ofMillis(250));
        assertThat(RemoteWorkers.duration("250ms")).isEqualTo(Duration.ofMillis(250));
        assertThat(RemoteWorkers.duration("20s")).isEqualTo(Duration.ofSeconds(20));
        assertThat(RemoteWorkers.duration("1h")).isEqualTo(Duration.ofHours(1));
        assertThat(RemoteWorkers.duration("PT1M30S")).isEqualTo(Duration.ofSeconds(90));
        assertThatThrownBy(() -> RemoteWorkers.duration("soon")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void anInvalidValueNamesItsKey() {
        assertThatThrownBy(() -> RemoteWorkers.bind(Map.of("eventconductor.worker.remote.concurrency", "many"),
                new RemoteWorkerProperties(), false))
                .hasMessageContaining("eventconductor.worker.remote.concurrency");
    }

    @Test
    void withNothingToServeItSaysSo() {
        assertThatThrownBy(() -> RemoteWorkers.builder().config(Map.of("url", "http://engine")).build())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("no TaskRegistration");
        assertThatThrownBy(() -> RemoteWorkers.builder().registrations(List.of(sayHello())).build())
                .hasMessageContaining("eventconductor.worker.remote.url is required");
    }

    /** What a worker without Spring loads: none of it may name a Spring class. */
    @Test
    void theWorkerWithoutSpringLoadsNoSpringClass() throws IOException {
        for (var type : List.of(RemoteWorkers.class, RemoteWorker.class, GrpcDelivery.class,
                io.mateu.workflow.worker.remote.http.HttpLongPollTransport.class,
                io.mateu.workflow.worker.remote.http.SseTaskTransport.class,
                io.mateu.workflow.worker.api.TaskDispatcher.class, io.mateu.workflow.worker.api.TaskRegistry.class)) {
            try (InputStream bytes = type.getResourceAsStream(type.getSimpleName() + ".class")) {
                assertThat(new String(bytes.readAllBytes(), StandardCharsets.ISO_8859_1))
                        .as(type.getName()).doesNotContain("org/springframework");
            }
        }
    }

    @Test
    void theGrpcMessageSizeDefaultsToTheEnginesAndReadsBytesOrUnits() {
        var grpc = new RemoteWorkerProperties().getGrpc();
        assertThat(grpc.maxMessageBytes()).as("the engine's max-inbound-message-size").isEqualTo(16 * 1024 * 1024);

        var bound = new RemoteWorkerProperties();
        RemoteWorkers.bind(Map.of("eventconductor.worker.remote.grpc.max-message-size", "32MB"), bound, false);
        assertThat(bound.getGrpc().maxMessageBytes()).isEqualTo(32 * 1024 * 1024);

        grpc.setMaxMessageSize("8388608");
        assertThat(grpc.maxMessageBytes()).isEqualTo(8 * 1024 * 1024);
        grpc.setMaxMessageSize(" 512 kb ");
        assertThat(grpc.maxMessageBytes()).isEqualTo(512 * 1024);
        for (var wrong : List.of("lots", "-1", "0", "4GB", "")) {
            assertThatThrownBy(() -> grpc.setMaxMessageSize(wrong)).as(wrong)
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("grpc.max-message-size");
        }
    }
}
