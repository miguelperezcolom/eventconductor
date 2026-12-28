package io.mateu.workflow.worker.remote.grpc;

import io.mateu.workflow.worker.api.TaskDispatcher;
import io.mateu.workflow.worker.api.TaskFailure;
import io.mateu.workflow.worker.api.TaskHandler;
import io.mateu.workflow.worker.api.TaskRegistration;
import io.mateu.workflow.worker.api.TaskRegistry;
import io.mateu.workflow.worker.api.TaskTracing;
import io.mateu.workflow.worker.grpc.WorkerMessage;
import io.mateu.workflow.worker.remote.RemoteWorker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** The worker loop and the gRPC transport together against an in-process engine door. */
class RemoteWorkerOverGrpcTest {

    public record In(String name) {
    }

    public record Out(String greeting) {
    }

    FakeGrpcEngine engine;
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

    private RemoteWorker overTheNetwork() {
        var transport = new GrpcStreamTransport(new GrpcStreamTransport.Config("localhost:" + engine.port(), false, "key",
                Map.of(), "w-grpc", 2, Duration.ofSeconds(5), Duration.ofSeconds(30)));
        TaskHandler<In, Out> handler = (input, context) -> new Out("Hello, " + input.name());
        var registry = new TaskRegistry(List.of(new TaskRegistration<>("step", 1, "greetings", In.class, Out.class, handler)));
        return new RemoteWorker(transport, new RemoteWorker.Settings("w-grpc", List.of("greetings"), 1, Duration.ofSeconds(2),
                Duration.ofSeconds(30), null, Duration.ofMillis(50), Duration.ofMillis(200), 3, Duration.ofSeconds(1)),
                (sink, cancellations) -> new TaskDispatcher(registry, sink, cancellations, true, TaskTracing.NOOP));
    }

    private void awaitDone(int tasks) {
        await().atMost(Duration.ofSeconds(20)).until(() -> engine.of(WorkerMessage.KindCase.COMPLETE).size() == tasks);
    }

    /** As a context's lifecycle does: the channel it closed is opened again. */
    @Test
    void aWorkerStoppedAndStartedAgainServesAgain() throws Exception {
        engine = new FakeGrpcEngine(true, true);
        worker = overTheNetwork();
        worker.start();
        await().atMost(Duration.ofSeconds(20)).until(engine::connected);
        engine.push(FakeGrpcEngine.task("before", 1));
        awaitDone(1);
        worker.stop();

        worker.start();
        await().atMost(Duration.ofSeconds(20)).until(() -> engine.of(WorkerMessage.KindCase.HELLO).size() == 2);
        engine.push(FakeGrpcEngine.task("after", 1));
        awaitDone(2);
        assertThat(worker.engineUnavailable()).isFalse();
    }

    /** It is told, and nobody waits for its answer. */
    @Test
    void anEngineThatDoesNotAnswerDoesNotHoldUpTheStop() throws Exception {
        engine = new FakeGrpcEngine(true, true);
        engine.responder = message -> message.getKindCase() == WorkerMessage.KindCase.HELLO ? FakeGrpcEngine.ack(message) : null;
        worker = overTheNetwork();
        worker.start();
        await().atMost(Duration.ofSeconds(20)).until(engine::connected);
        for (int i = 0; i < 4; i++) {
            engine.push(FakeGrpcEngine.task("t-" + i, 1));
        }
        await().atMost(Duration.ofSeconds(20)).until(() -> !engine.of(WorkerMessage.KindCase.COMPLETE).isEmpty());

        var started = System.nanoTime();
        worker.stop();

        // The grace (1 s) for the one that waits for its answer, and closing the channel.
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(15));
    }

    @Test
    void servesPushedTasksCompletesFailsAndHeartbeatsOnTheStream() throws Exception {
        engine = new FakeGrpcEngine(true);
        var transport = new GrpcStreamTransport(new GrpcStreamTransport.Config("in-process", false, "key", Map.of(),
                "w-grpc", 2, Duration.ofSeconds(2), Duration.ofSeconds(2)), engine.channel(), true);
        var calls = new AtomicInteger();
        TaskHandler<In, Out> handler = (input, context) -> {
            if (calls.incrementAndGet() == 2) {
                throw new TaskFailure("NO_NAME", "who?", false);
            }
            context.warn("looking " + input.name() + " up");
            context.resource("profile", "https://crm.example.com/ana");
            context.variable("progress", 50);
            Thread.sleep(500);
            return new Out("Hello, " + input.name());
        };
        var registry = new TaskRegistry(List.of(new TaskRegistration<>("step", 1, "greetings", In.class, Out.class, handler)));
        var settings = new RemoteWorker.Settings("w-grpc", List.of("greetings"), 2, Duration.ofMillis(300),
                Duration.ofSeconds(3), Duration.ofMillis(200), Duration.ofMillis(50), Duration.ofMillis(200), 5,
                Duration.ofSeconds(5));
        worker = new RemoteWorker(transport, settings, (sink, cancellations) ->
                new TaskDispatcher(registry, sink, cancellations, true, TaskTracing.NOOP));
        worker.start();

        await().atMost(Duration.ofSeconds(5)).until(engine::connected);
        engine.push(FakeGrpcEngine.task("ok", 1));
        await().atMost(Duration.ofSeconds(5)).until(() -> !engine.of(WorkerMessage.KindCase.COMPLETE).isEmpty());
        engine.push(FakeGrpcEngine.task("bad", 1));
        await().atMost(Duration.ofSeconds(5)).until(() -> !engine.of(WorkerMessage.KindCase.FAIL).isEmpty());

        var complete = engine.of(WorkerMessage.KindCase.COMPLETE).getFirst().getComplete();
        assertThat(complete.getTaskId()).isEqualTo("ok");
        assertThat(complete.getVariablesJson()).contains("\"greeting\":\"Hello, Ana\"");
        var fail = engine.of(WorkerMessage.KindCase.FAIL).getFirst().getFail();
        assertThat(fail.getCode()).isEqualTo("NO_NAME: who?");
        assertThat(fail.getRetryable()).isFalse();
        assertThat(engine.of(WorkerMessage.KindCase.HEARTBEAT)).isNotEmpty();
        assertThat(engine.of(WorkerMessage.KindCase.HELLO)).hasSize(1);
        var log = engine.of(WorkerMessage.KindCase.LOG).getFirst().getLog();
        assertThat(log.getLevel()).isEqualTo(io.mateu.workflow.worker.grpc.Log.Level.WARNING);
        assertThat(log.getMessage()).isEqualTo("looking Ana up");
        assertThat(log.getAttempt()).isEqualTo(1);
        assertThat(engine.of(WorkerMessage.KindCase.RESOURCE).getFirst().getResource().getUrl())
                .isEqualTo("https://crm.example.com/ana");
        assertThat(engine.of(WorkerMessage.KindCase.VARIABLES).getFirst().getVariables().getVariablesJson())
                .isEqualTo("{\"progress\":\"50\"}");
    }
}
