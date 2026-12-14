package io.mateu.workflow.worker.remote;

import io.mateu.workflow.worker.api.TaskDispatcher;
import io.mateu.workflow.worker.api.TaskFailure;
import io.mateu.workflow.worker.api.TaskHandler;
import io.mateu.workflow.worker.api.TaskRegistration;
import io.mateu.workflow.worker.api.TaskRegistry;
import io.mateu.workflow.worker.api.TaskTracing;
import io.mateu.workflow.worker.remote.http.HttpLongPollTransport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** The worker loop and the HTTP transport together, over a real socket, against the fake engine. */
class RemoteWorkerOverHttpTest {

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

    RemoteWorker worker(String url, TaskHandler<In, Out> handler) {
        var transport = new HttpLongPollTransport(new HttpLongPollTransport.Config(URI.create(url), null, "key",
                null, Map.of("X-Taller-Web", "web"), "w-http", Duration.ofSeconds(1), Duration.ofSeconds(5)));
        var registry = new TaskRegistry(List.of(new TaskRegistration<>("step", 1, "greetings", In.class, Out.class,
                handler)));
        var settings = new RemoteWorker.Settings("w-http", List.of("greetings"), 2, Duration.ofMillis(500),
                Duration.ofSeconds(3), Duration.ofMillis(200), Duration.ofMillis(50), Duration.ofMillis(200), 5,
                Duration.ofSeconds(5));
        worker = new RemoteWorker(transport, settings, (sink, cancellations) ->
                new TaskDispatcher(registry, sink, cancellations, true, TaskTracing.NOOP));
        worker.start();
        return worker;
    }

    @Test
    void servesTasksCompletesFailsAndHeartbeats() {
        engine = new FakeEngine().start();
        var calls = new AtomicInteger();
        worker(engine.url(), (input, context) -> {
            if (calls.incrementAndGet() == 2) {
                throw new TaskFailure("NO_NAME", "who?", false);
            }
            Thread.sleep(500);
            return new Out("Hello, " + input.name());
        });
        var ok = engine.enqueue("greetings", Map.of("name", "Ana"));
        await().atMost(Duration.ofSeconds(5)).until(() -> engine.completed.containsKey(ok.id));
        var bad = engine.enqueue("greetings", Map.of("name", ""));
        await().atMost(Duration.ofSeconds(5)).until(() -> engine.failed.containsKey(bad.id));

        assertThat(engine.completed.get(ok.id).path("variables").path("greeting").asText()).isEqualTo("Hello, Ana");
        assertThat(engine.failed.get(bad.id).path("code").asText()).isEqualTo("NO_NAME: who?");
        assertThat(engine.failed.get(bad.id).path("retryable").asBoolean()).isFalse();
        assertThat(engine.requestsTo("heartbeat")).isNotEmpty();
        assertThat(engine.requests).allSatisfy(r -> {
            assertThat(r.header("X-Api-Key")).isEqualTo("key");
            assertThat(r.header("X-Taller-Web")).isEqualTo("web");
        });
    }

    @Test
    void anEngineThatIsDownAtStartupIsWaitedForAndServedOnceUp() throws Exception {
        var port = FakeEngine.freePort();
        worker("http://127.0.0.1:" + port, (input, context) -> new Out("Hello, " + input.name()));
        await().atMost(Duration.ofSeconds(5)).until(worker::engineUnavailable);

        engine = new FakeEngine(port).start();
        var task = engine.enqueue("greetings", Map.of("name", "Luis"));

        await().atMost(Duration.ofSeconds(10)).until(() -> engine.completed.containsKey(task.id));
        assertThat(worker.engineUnavailable()).isFalse();
    }

    @Test
    void aTaskCancelledWhileItRunsIsNotReported() {
        engine = new FakeEngine().start();
        var sawCancel = new AtomicInteger();
        worker(engine.url(), (input, context) -> {
            await().atMost(Duration.ofSeconds(5)).until(context::isCancelled);
            sawCancel.incrementAndGet();
            return new Out("late");
        });
        var task = engine.enqueue("greetings", Map.of("name", "Eva"));
        await().atMost(Duration.ofSeconds(5)).until(() -> !engine.requestsTo("activate").isEmpty()
                && engine.tasks.get(task.id).leased);
        engine.cancel(task.id);

        await().atMost(Duration.ofSeconds(5)).until(() -> sawCancel.get() == 1);
        assertThat(engine.requestsTo("complete")).isEmpty();
    }

    @Test
    void aHandlerReportsLogsResourcesAndVariablesWhileItRuns() {
        engine = new FakeEngine().start();
        worker(engine.url(), (input, context) -> {
            context.progress("looking up " + input.name());
            context.warn("directory is slow");
            context.resource("Profile", "https://directory.example.com/" + input.name());
            context.variable("stage", "looked-up");
            return new Out("Hello, " + input.name());
        });
        var task = engine.enqueue("greetings", Map.of("name", "Ana"));
        await().atMost(Duration.ofSeconds(5)).until(() -> engine.completed.containsKey(task.id));

        assertThat(engine.reported).extracting(FakeEngine.Report::endpoint)
                .containsExactly("log", "log", "resources", "variables");
        assertThat(engine.reported.get(0).body().path("message").asText()).isEqualTo("looking up Ana");
        assertThat(engine.reported.get(1).body().path("level").asText()).isEqualTo("Warning");
        assertThat(engine.reported.get(2).body().path("url").asText()).isEqualTo("https://directory.example.com/Ana");
        assertThat(engine.reported.get(3).body().path("variables").path("stage").asText()).isEqualTo("looked-up");
    }

    @Test
    void reportsTheEngineRefusesNeverBreakTheTask() {
        engine = new FakeEngine().start();
        engine.overrides.put("log", request -> FakeEngine.Answer.of(500, "{}"));
        engine.overrides.put("resources", request -> FakeEngine.Answer.of(400, "{}"));
        engine.overrides.put("variables", request -> FakeEngine.Answer.of(503, "{}"));
        worker(engine.url(), (input, context) -> {
            context.log("hi");
            context.resource("r", "https://example.com");
            context.variable("v", "1");
            return new Out("Hello, " + input.name());
        });
        var task = engine.enqueue("greetings", Map.of("name", "Ana"));
        await().atMost(Duration.ofSeconds(5)).until(() -> engine.completed.containsKey(task.id));

        // one attempt each: a report is never retried
        assertThat(engine.requestsTo("log")).hasSize(1);
        assertThat(engine.requestsTo("variables")).hasSize(1);
        assertThat(engine.failed).isEmpty();
    }
}
