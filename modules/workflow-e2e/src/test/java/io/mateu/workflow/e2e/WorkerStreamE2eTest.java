package io.mateu.workflow.e2e;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.application.httpworkers.HttpTaskStreams;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.e2e.support.E2eConfig;
import io.mateu.workflow.e2e.support.E2eTestApplication;
import io.mateu.workflow.e2e.support.TestWorker;
import io.mateu.workflow.worker.api.TaskHandler;
import io.mateu.workflow.worker.api.TaskRegistration;
import io.mateu.workflow.worker.api.WorkerApiAutoConfiguration;
import io.mateu.workflow.worker.remote.RemoteWorkerLifecycle;
import io.mateu.workflow.worker.remote.WorkerRemoteAutoConfiguration;
import io.mateu.workflow.worker.remote.http.SseTaskTransport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Task streams over SSE (2.50) against the real engine in a servlet container: a task leased and pushed on
 * {@code GET /workflow/api/workers/stream}, answered on the ordinary HTTP endpoint, completes the process;
 * the stream never holds more than {@code maxTasks}; no credential, no stream; and worker-remote with
 * {@code delivery=sse} serving a step end to end.
 */
@SpringBootTest(classes = E2eTestApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.main.web-application-type=servlet",
                "spring.autoconfigure.exclude=",
                "workflow.workers.http.enabled=true",
                "workflow.workers.http.topics=http-payments",
                "workflow.workers.http.api-keys.remote=remote-key",
                "workflow.workers.http.poll-interval=200ms",
                "workflow.workers.http.sse.keepalive=1s",
        })
@Import(E2eConfig.class)
class WorkerStreamE2eTest extends AbstractE2eTest {

    static final ObjectMapper JSON = new ObjectMapper();

    @LocalServerPort int port;
    @Autowired HttpTaskStreams streams;

    private final HttpClient http = HttpClient.newHttpClient();
    private final List<AutoCloseable> closing = new ArrayList<>();

    @AfterEach
    void close() throws Exception {
        for (var closeable : closing.reversed()) {
            closeable.close();
        }
        await().atMost(Duration.ofSeconds(10)).until(() -> streams.openCount() == 0);
    }

    record Event(String name, String data) {
    }

    /** An open stream, its events read into a queue by a background thread. */
    final class Stream implements AutoCloseable {
        final HttpResponse<InputStream> response;
        final LinkedBlockingQueue<Event> events = new LinkedBlockingQueue<>();

        Stream(HttpResponse<InputStream> response) {
            this.response = response;
            var reader = new Thread(this::read, "e2e-sse-reader");
            reader.setDaemon(true);
            reader.start();
        }

        private void read() {
            try (var lines = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
                String name = null;
                var data = new StringBuilder();
                String line;
                while ((line = lines.readLine()) != null) {
                    if (line.isEmpty()) {
                        if (name != null) {
                            events.add(new Event(name, data.toString()));
                        }
                        name = null;
                        data.setLength(0);
                    } else if (line.startsWith("event:")) {
                        name = line.substring(6).trim();
                    } else if (line.startsWith("data:")) {
                        data.append(line.substring(5).stripLeading());
                    }
                }
            } catch (Exception ignored) {
                // closed
            }
        }

        /** The next event of that name, skipping others (pings), within {@code millis}; null if none. */
        Event next(String name, long millis) throws InterruptedException {
            var deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
            while (true) {
                var left = deadline - System.nanoTime();
                if (left <= 0) {
                    return null;
                }
                var event = events.poll(left, TimeUnit.NANOSECONDS);
                if (event != null && event.name().equals(name)) {
                    return event;
                }
            }
        }

        JsonNode task(long millis) throws Exception {
            var event = next("task", millis);
            return event == null ? null : JSON.readTree(event.data());
        }

        @Override
        public void close() throws Exception {
            response.body().close();
        }
    }

    private HttpResponse<InputStream> request(String key, int maxTasks) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port
                        + "/workflow/api/workers/stream?workerId=py-1&topics=http-payments,other&maxTasks=" + maxTasks
                        + "&leaseMs=30000"))
                .header("Accept", "text/event-stream").timeout(Duration.ofSeconds(10)).GET();
        if (key != null) {
            builder.header("X-Api-Key", key);
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
    }

    private Stream open(int maxTasks) throws Exception {
        var response = request("remote-key", maxTasks);
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type").orElse("")).startsWith("text/event-stream");
        var stream = new Stream(response);
        closing.add(stream);
        var open = stream.next("open", 5_000);
        assertThat(open).isNotNull();
        assertThat(JSON.readTree(open.data()).path("maxTasks").asInt()).isEqualTo(maxTasks);
        return stream;
    }

    private int complete(JsonNode task, Map<String, Object> variables) throws Exception {
        var body = JSON.writeValueAsString(Map.of("leaseToken", task.path("leaseToken").asText(),
                "attempt", task.path("attempt").asInt(), "variables", variables));
        return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/workflow/api/workers/tasks/"
                                + task.path("id").asText() + "/complete"))
                        .header("X-Api-Key", "remote-key").header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    /** One worker runs a task and stops; what is started from then on goes to the other, not to the stream of the first. */
    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void aWorkerThatIsStoppingIsPushedNoMoreTasks() throws Exception {
        worker.on("ship", TestWorker.succeed());
        var finish = new java.util.concurrent.CountDownLatch(1);
        var ranByOld = new java.util.concurrent.atomic.AtomicInteger();
        TaskHandler<Map<String, Object>, Map<String, Object>> slow = (input, context) -> {
            ranByOld.incrementAndGet();
            finish.await(60, TimeUnit.SECONDS);
            return Map.of();
        };
        var registry = new io.mateu.workflow.worker.api.TaskRegistry((List) List.of(
                new TaskRegistration("charge", 1, "http-payments", Map.class, Map.class, slow)));
        var old = new io.mateu.workflow.worker.remote.RemoteWorker(new SseTaskTransport(
                new io.mateu.workflow.worker.remote.http.HttpLongPollTransport.Config(URI.create("http://localhost:" + port),
                        null, "remote-key", null, Map.of(), "old", Duration.ofSeconds(5), Duration.ofSeconds(10))),
                new io.mateu.workflow.worker.remote.RemoteWorker.Settings("old", List.of("http-payments"), 3, Duration.ofSeconds(5),
                        Duration.ofSeconds(60), null, Duration.ofMillis(100), Duration.ofMillis(500), 3, Duration.ofSeconds(60)),
                (sink, cancellations) -> new io.mateu.workflow.worker.api.TaskDispatcher(registry, sink, cancellations, false,
                        io.mateu.workflow.worker.api.TaskTracing.NOOP));
        old.start();
        closing.add(old::stop);
        closing.add(finish::countDown);
        createProcess("http-worker", "sse-stopping-0", new Variable("amount", "1"));
        await().atMost(Duration.ofSeconds(20)).until(() -> old.inFlight() == 1);

        var stopped = java.util.concurrent.CompletableFuture.runAsync(old::stop);
        await().atMost(Duration.ofSeconds(20)).until(() -> !old.isRunning());
        TimeUnit.MILLISECONDS.sleep(1500);
        createProcess("http-worker", "sse-stopping-1", new Variable("amount", "1"));
        TimeUnit.MILLISECONDS.sleep(500); // a stream still open would have it by now
        var other = open(1);

        var task = other.task(20_000);
        assertThat(task).as("not leased to the stopping worker").isNotNull();
        assertThat(task.path("processId").asText()).isEqualTo(process("sse-stopping-1").getId());
        assertThat(complete(task, Map.of())).isEqualTo(204);
        finish.countDown();
        stopped.get(60, TimeUnit.SECONDS);
        assertThat(ranByOld).hasValue(1);
        await().atMost(Duration.ofSeconds(20)).until(() -> process("sse-stopping-0").getStatus() == ProcessStatus.COMPLETED);
    }

    @Test
    void aTaskStreamedOverSseAndAnsweredOverHttpCompletesTheProcess() throws Exception {
        worker.on("ship", TestWorker.succeed());
        var stream = open(1);

        createProcess("http-worker", "sse-1", new Variable("amount", "42"));

        var task = stream.task(10_000);
        assertThat(task).as("a task pushed on the stream").isNotNull();
        assertThat(task.path("stepId").asText()).isEqualTo("charge");
        assertThat(task.path("processId").asText()).isEqualTo(process("sse-1").getId());
        assertThat(task.path("topic").asText()).isEqualTo("http-payments");
        assertThat(task.path("variables").path("amount").asText()).isEqualTo("42");
        assertThat(task.path("attempt").asInt()).isPositive();
        assertThat(task.path("delivery").asInt()).isEqualTo(1);
        assertThat(task.path("leaseToken").asText()).isNotBlank();
        assertThat(task.path("deadline").asText()).endsWith("Z");

        assertThat(complete(task, Map.of("chargeId", "ch-sse"))).isEqualTo(204);

        await().atMost(Duration.ofSeconds(10)).until(() -> process("sse-1").getStatus() == ProcessStatus.COMPLETED);
        var shipped = worker.received().stream().filter(r -> r.stepId().equals("ship")).findFirst().orElseThrow();
        assertThat(shipped.variables()).contains(new Variable("chargeId", "ch-sse"));
        assertThat(stream.next("ping", 3_000)).as("an idle stream is kept alive").isNotNull();
    }

    @Test
    void aStreamNeverHoldsMoreThanMaxTasksUnanswered() throws Exception {
        worker.on("ship", TestWorker.succeed());
        var stream = open(1);
        createProcess("http-worker", "sse-2a", new Variable("amount", "1"));
        createProcess("http-worker", "sse-2b", new Variable("amount", "2"));

        var first = stream.task(10_000);
        assertThat(first).isNotNull();
        assertThat(stream.task(1_500)).as("the second waits for the first's answer").isNull();

        assertThat(complete(first, Map.of())).isEqualTo(204);
        var second = stream.task(10_000);
        assertThat(second).isNotNull();
        assertThat(second.path("id").asText()).isNotEqualTo(first.path("id").asText());
        assertThat(complete(second, Map.of())).isEqualTo(204);

        await().atMost(Duration.ofSeconds(10)).until(() -> process("sse-2a").getStatus() == ProcessStatus.COMPLETED
                && process("sse-2b").getStatus() == ProcessStatus.COMPLETED);
    }

    @Test
    void withoutACredentialThereIsNoStream() throws Exception {
        var response = request(null, 1);
        response.body().close();
        assertThat(response.statusCode()).isEqualTo(401);
        var wrong = request("not-a-key", 1);
        wrong.body().close();
        assertThat(wrong.statusCode()).isEqualTo(401);
        assertThat(streams.openCount()).isZero();
    }

    // -- worker-remote with delivery=sse --------------------------------------------------------------------

    public record ChargeIn(String amount) {
    }

    public record ChargeOut(String chargeId) {
    }

    @ImportAutoConfiguration({WorkerApiAutoConfiguration.class, WorkerRemoteAutoConfiguration.class})
    static class SseWorkerApplication {
        static volatile Function<ChargeIn, ChargeOut> behaviour;

        @Bean
        TaskRegistration<ChargeIn, ChargeOut> charge() {
            return new TaskRegistration<>("charge", 1, "http-payments", ChargeIn.class, ChargeOut.class,
                    (TaskHandler<ChargeIn, ChargeOut>) (input, context) -> behaviour.apply(input));
        }
    }

    @Test
    void aRemoteWorkerWithDeliverySseServesTheStepAndTheProcessCompletes() {
        worker.on("ship", TestWorker.succeed());
        SseWorkerApplication.behaviour = input -> new ChargeOut("ch-" + input.amount());
        var context = new SpringApplicationBuilder(SseWorkerApplication.class)
                .web(WebApplicationType.NONE)
                .properties(
                        "spring.config.name=remote-worker-sse-e2e",
                        "eventconductor.worker.remote.url=http://localhost:" + port,
                        "eventconductor.worker.remote.api-key=remote-key",
                        "eventconductor.worker.remote.delivery=sse",
                        "eventconductor.worker.remote.concurrency=2",
                        "eventconductor.worker.remote.wait=2s",
                        "eventconductor.worker.remote.lease=10s",
                        "eventconductor.worker.remote.backoff-initial=100ms",
                        "eventconductor.worker.remote.backoff-max=500ms",
                        "eventconductor.worker.remote.shutdown-grace=2s")
                .run();
        closing.add(context);
        var remote = context.getBean(RemoteWorkerLifecycle.class);
        assertThat(context.getBean(io.mateu.workflow.worker.remote.RemoteTaskTransport.class))
                .isInstanceOf(SseTaskTransport.class);

        createProcess("http-worker", "sse-3", new Variable("amount", "7"));
        createProcess("http-worker", "sse-4", new Variable("amount", "8"));

        await().atMost(Duration.ofSeconds(15)).until(() -> process("sse-3").getStatus() == ProcessStatus.COMPLETED
                && process("sse-4").getStatus() == ProcessStatus.COMPLETED);
        var charges = worker.received().stream().filter(r -> r.stepId().equals("ship"))
                .flatMap(r -> r.variables().stream()).filter(v -> v.name().equals("chargeId")).map(Variable::value)
                .toList();
        assertThat(charges).contains("ch-7", "ch-8");
        assertThat(worker.invocationsOf("charge")).isZero();
        assertThat(remote.worker().engineUnavailable()).isFalse();
        await().atMost(Duration.ofSeconds(5)).until(() -> streams.openCount() == 1);
    }
}
