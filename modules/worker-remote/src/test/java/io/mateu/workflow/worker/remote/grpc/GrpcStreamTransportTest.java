package io.mateu.workflow.worker.remote.grpc;

import io.mateu.workflow.dtos.MessageType;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.worker.FailureMarkers;
import io.mateu.workflow.worker.grpc.Ack;
import io.mateu.workflow.worker.grpc.Cancelled;
import io.mateu.workflow.worker.grpc.EngineMessage;
import io.mateu.workflow.worker.grpc.Log;
import io.mateu.workflow.worker.grpc.WorkerMessage;
import io.mateu.workflow.worker.remote.RemoteTask;
import io.mateu.workflow.worker.remote.RemoteTaskTransport.LeaseStatus;
import io.mateu.workflow.worker.remote.RemoteTaskTransport.ReplyOutcome;
import io.mateu.workflow.worker.remote.RemoteTransportException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

class GrpcStreamTransportTest {

    private static final List<String> TOPICS = List.of("greetings");
    private static final Duration LEASE = Duration.ofSeconds(30);

    FakeGrpcEngine engine;
    GrpcStreamTransport transport;

    @AfterEach
    void close() {
        if (transport != null) {
            transport.close();
        }
        if (engine != null) {
            engine.close();
        }
    }

    GrpcStreamTransport transport(String key, Duration requestTimeout) {
        transport = new GrpcStreamTransport(new GrpcStreamTransport.Config("in-process", false, key,
                Map.of("X-Gateway-Key", "gw"), "w-grpc", 3, Duration.ofSeconds(2), requestTimeout),
                engine.channel(), true);
        return transport;
    }

    GrpcStreamTransport connected() throws Exception {
        engine = new FakeGrpcEngine(true);
        var t = transport("key", Duration.ofSeconds(2));
        assertThat(t.receive(TOPICS, 3, LEASE, Duration.ZERO)).isEmpty();
        return t;
    }

    @Test
    void stoppingTellsTheEngineAndGivesBackWhatNobodyReceived() throws Exception {
        var t = connected();
        engine.push(FakeGrpcEngine.task("waiting", 1));
        engine.push(FakeGrpcEngine.task("also", 1));
        await().atMost(Duration.ofSeconds(10)).until(() -> engine.of(WorkerMessage.KindCase.HELLO).size() == 1
                && t.buffered() == 2);

        t.deactivate();
        engine.push(FakeGrpcEngine.task("on-its-way", 1));

        await().atMost(Duration.ofSeconds(10)).until(() -> engine.of(WorkerMessage.KindCase.RELEASE).size() == 3);
        assertThat(engine.of(WorkerMessage.KindCase.STOPPING)).hasSize(1);
        assertThat(engine.of(WorkerMessage.KindCase.RELEASE)).extracting(m -> m.getRelease().getTaskId() + " " + m.getRelease().getLeaseToken())
                .containsExactlyInAnyOrder("waiting lt-waiting", "also lt-also", "on-its-way lt-on-its-way");
        assertThat(t.receive(TOPICS, 3, LEASE, Duration.ofSeconds(5))).isEmpty();
    }

    /** What it still runs is answered on another stream when that one breaks, and that one is given no tasks either. */
    @Test
    void aStreamOpenedWhileStoppingSaysSo() throws Exception {
        var t = connected();
        t.deactivate();
        engine.hangUp();
        await().atMost(Duration.ofSeconds(10)).ignoreExceptions().until(() -> t.complete(GrpcStreamTransport.toTask(
                FakeGrpcEngine.task("running", 1)), List.of()) == ReplyOutcome.ACCEPTED);
        assertThat(engine.of(WorkerMessage.KindCase.STOPPING)).hasSize(2);
    }

    /** An engine that does not know the messages refuses them: its tasks wait for their leases, nothing else changes. */
    @Test
    void stoppingAgainstAnEarlierEngineChangesNothing() throws Exception {
        var t = connected();
        engine.responder = m -> switch (m.getKindCase()) {
            case STOPPING, RELEASE -> FakeGrpcEngine.error(m, "unknown", "INVALID");
            default -> FakeGrpcEngine.ack(m);
        };
        t.deactivate();
        var running = GrpcStreamTransport.toTask(FakeGrpcEngine.task("running", 1));
        assertThatThrownBy(() -> t.release(running)).isInstanceOf(RemoteTransportException.class);
        assertThat(t.complete(running, List.of())).isEqualTo(ReplyOutcome.ACCEPTED);
    }

    @Test
    void helloCarriesTheWorkerItsTopicsCreditAndLeaseAndPushedTasksAreHandedOutUpToMax() throws Exception {
        var t = connected();
        var hello = engine.of(WorkerMessage.KindCase.HELLO).getFirst().getHello();
        assertThat(hello.getWorkerId()).isEqualTo("w-grpc");
        assertThat(hello.getTopicsList()).containsExactly("greetings");
        assertThat(hello.getMaxTasks()).isEqualTo(3);
        assertThat(hello.getLeaseMs()).isEqualTo(30_000);
        assertThat(engine.keys).containsExactly("key");
        assertThat(engine.gatewayKeys).containsExactly("gw");
        assertThat(t.describe()).isEqualTo("gRPC stream to in-process (plaintext)");

        engine.push(FakeGrpcEngine.task("t1", 2));
        engine.push(FakeGrpcEngine.task("t2", 1));
        engine.push(FakeGrpcEngine.task("t3", 1));
        Thread.sleep(200);
        var first = t.receive(TOPICS, 2, LEASE, Duration.ofSeconds(2));
        var rest = t.receive(TOPICS, 2, LEASE, Duration.ofSeconds(2));
        assertThat(first).extracting(RemoteTask::id).containsExactly("t1", "t2");
        assertThat(rest).extracting(RemoteTask::id).containsExactly("t3");
        var task = first.getFirst();
        assertThat(task.attempt()).isEqualTo(2);
        assertThat(task.processId()).isEqualTo("p-t1");
        assertThat(task.leaseToken()).isEqualTo("lt-t1");
        assertThat(task.variables()).containsExactly(new Variable("name", "Ana"), new Variable("n", "3"));
        assertThat(t.receive(TOPICS, 2, LEASE, Duration.ofMillis(50))).isEmpty();
        assertThat(engine.of(WorkerMessage.KindCase.HELLO)).as("one stream for all of it").hasSize(1);
    }

    @Test
    void repliesMapLikeTheHttpStatuses() throws Exception {
        var t = connected();
        var task = new RemoteTask("t1", "p", "wf", "step", "step", "greetings", List.of(), 4, 1, "lt", null);

        assertThat(t.complete(task, List.of(new Variable("greeting", "Hi"), new Variable("n", "3")))).isEqualTo(ReplyOutcome.ACCEPTED);
        var complete = engine.of(WorkerMessage.KindCase.COMPLETE).getFirst();
        assertThat(complete.getComplete().getAttempt()).isEqualTo(4);
        assertThat(complete.getComplete().getVariablesJson()).isEqualTo("{\"greeting\":\"Hi\",\"n\":\"3\"}");
        assertThat(complete.getRequestId()).isPositive();

        assertThat(t.fail(task, FailureMarkers.nonRetryable("CARD: declined"))).isEqualTo(ReplyOutcome.ACCEPTED);
        var fail = engine.of(WorkerMessage.KindCase.FAIL).getFirst().getFail();
        assertThat(fail.getCode()).isEqualTo("CARD: declined");
        assertThat(fail.getRetryable()).isFalse();
        t.fail(task, null);
        assertThat(engine.of(WorkerMessage.KindCase.FAIL).get(1).getFail().getCode()).isEqualTo("ERROR");
        assertThat(engine.of(WorkerMessage.KindCase.FAIL).get(1).getFail().getRetryable()).isTrue();

        for (var gone : List.of("NOT_FOUND", "STALE_ATTEMPT", "LEASE_LOST", "CANCELLED")) {
            engine.responder = m -> FakeGrpcEngine.error(m, "complete", gone);
            assertThat(t.complete(task, null)).as(gone).isEqualTo(ReplyOutcome.GONE);
        }
        engine.responder = m -> FakeGrpcEngine.error(m, "complete", "UNAVAILABLE");
        assertThatThrownBy(() -> t.complete(task, null)).isInstanceOfSatisfying(RemoteTransportException.class,
                e -> assertThat(e.retryable()).isTrue());
        engine.responder = m -> FakeGrpcEngine.error(m, "fail", "INVALID");
        assertThatThrownBy(() -> t.fail(task, "x")).isInstanceOfSatisfying(RemoteTransportException.class,
                e -> assertThat(e.retryable()).isFalse());
        // What the reply carries is refused: not retryable, and marked so the worker fails the task instead.
        for (var refused : List.of("INVALID", "REJECTED")) {
            engine.responder = m -> FakeGrpcEngine.error(m, "complete", refused);
            assertThatThrownBy(() -> t.complete(task, null)).as(refused)
                    .isInstanceOfSatisfying(RemoteTransportException.class, e -> {
                        assertThat(e.retryable()).isFalse();
                        assertThat(e.invalid()).isTrue();
                    });
        }
        engine.responder = m -> FakeGrpcEngine.error(m, "complete", "UNAUTHENTICATED");
        assertThatThrownBy(() -> t.complete(task, null)).isInstanceOfSatisfying(RemoteTransportException.class,
                e -> assertThat(e.invalid()).isFalse());
        engine.responder = m -> EngineMessage.newBuilder().setCancelled(Cancelled.newBuilder().setRequestId(m.getRequestId())).build();
        assertThatThrownBy(() -> t.complete(task, null)).isInstanceOf(RemoteTransportException.class);
    }

    @Test
    void heartbeatsExtendOrLearnOfCancellationAndLoss() throws Exception {
        var t = connected();
        var task = new RemoteTask("t1", "p", "wf", "step", "step", "greetings", List.of(), null, 1, "lt", null);
        assertThat(t.extend(task, Duration.ofSeconds(20))).isEqualTo(LeaseStatus.ACTIVE);
        var beat = engine.of(WorkerMessage.KindCase.HEARTBEAT).getFirst().getHeartbeat();
        assertThat(beat.getLeaseToken()).isEqualTo("lt");
        assertThat(beat.getExtendMs()).isEqualTo(20_000);

        engine.responder = m -> EngineMessage.newBuilder().setCancelled(Cancelled.newBuilder().setTaskId("t1")
                .setRequestId(m.getRequestId())).build();
        assertThat(t.extend(task, LEASE)).isEqualTo(LeaseStatus.CANCELLED);
        engine.responder = m -> FakeGrpcEngine.error(m, "heartbeat", "CANCELLED");
        assertThat(t.extend(task, LEASE)).isEqualTo(LeaseStatus.CANCELLED);
        engine.responder = m -> FakeGrpcEngine.error(m, "heartbeat", "LEASE_LOST");
        assertThat(t.extend(task, LEASE)).isEqualTo(LeaseStatus.LOST);
        engine.responder = m -> FakeGrpcEngine.error(m, "heartbeat", "UNAVAILABLE");
        assertThatThrownBy(() -> t.extend(task, LEASE)).isInstanceOf(RemoteTransportException.class);
        engine.responder = m -> EngineMessage.newBuilder().setAck(Ack.newBuilder().setKind("heartbeat")
                .setRequestId(m.getRequestId())).build();
        assertThat(t.extend(task, LEASE)).isEqualTo(LeaseStatus.ACTIVE);
    }

    @Test
    void aCancellationPushedOutOfTurnReachesTheListener() throws Exception {
        engine = new FakeGrpcEngine(true);
        var t = transport("key", Duration.ofSeconds(2));
        var cancelled = new CopyOnWriteArrayList<String>();
        t.start(cancelled::add);
        t.receive(TOPICS, 1, LEASE, Duration.ZERO);
        engine.push(EngineMessage.newBuilder().setCancelled(Cancelled.newBuilder().setTaskId("t9")).build());
        // An Error nobody waits for is only logged.
        engine.push(EngineMessage.newBuilder().setError(io.mateu.workflow.worker.grpc.Error.newBuilder()
                .setTaskId("t8").setCode("NOT_FOUND").setKind("log")).build());
        await().atMost(Duration.ofSeconds(2)).until(() -> cancelled.contains("t9"));
    }

    @Test
    void aBrokenStreamIsRetryableAndTheNextReceiveReconnectsKeepingWhatWasBuffered() throws Exception {
        var t = connected();
        engine.push(FakeGrpcEngine.task("t1", 1));
        engine.hangUp();
        Thread.sleep(200);
        assertThat(t.receive(TOPICS, 1, LEASE, Duration.ofSeconds(2))).extracting(RemoteTask::id).containsExactly("t1");
        assertThat(engine.of(WorkerMessage.KindCase.HELLO)).as("reconnected on the next receive").hasSize(2);
        engine.hangUp();
        Thread.sleep(200);
        // The reply of a task taken on the old stream goes out on a new one.
        var task = new RemoteTask("t1", "p", "wf", "step", "step", "greetings", List.of(), 1, 1, "lt", null);
        assertThat(t.complete(task, List.of())).isEqualTo(ReplyOutcome.ACCEPTED);
        assertThat(engine.of(WorkerMessage.KindCase.HELLO)).hasSize(3);

    }

    @Test
    void aWaitingReceiveEndsWithARetryableErrorWhenTheEngineHangsUp() throws Exception {
        var t = connected();
        new Thread(() -> {
            try {
                Thread.sleep(200);
            } catch (InterruptedException ignored) {
            }
            engine.hangUp();
        }).start();
        assertThatThrownBy(() -> t.receive(TOPICS, 1, LEASE, Duration.ofSeconds(10)))
                .isInstanceOfSatisfying(RemoteTransportException.class, e -> {
                    assertThat(e.retryable()).isTrue();
                    assertThat(e.getMessage()).contains("UNAVAILABLE").contains("node going away");
                });
    }

    @Test
    void aRefusedKeyIsNotRetryableAndSaysWhatToCheck() throws Exception {
        engine = new FakeGrpcEngine(true);
        var t = transport("wrong", Duration.ofSeconds(2));
        assertThatThrownBy(() -> t.receive(TOPICS, 1, LEASE, Duration.ZERO))
                .isInstanceOfSatisfying(RemoteTransportException.class, e -> {
                    assertThat(e.retryable()).isFalse();
                    assertThat(e.getMessage()).contains("UNAUTHENTICATED").contains("api-key");
                });
    }

    @Test
    void anEngineWithoutTheDoorSaysSo() throws Exception {
        engine = new FakeGrpcEngine(false);
        var t = transport("key", Duration.ofSeconds(2));
        assertThatThrownBy(() -> t.receive(TOPICS, 1, LEASE, Duration.ZERO))
                .isInstanceOfSatisfying(RemoteTransportException.class, e -> {
                    assertThat(e.retryable()).isFalse();
                    assertThat(e.getMessage()).contains("UNIMPLEMENTED").contains("workflow.workers.grpc.enabled");
                });
    }

    @Test
    void aHelloTheEngineRefusesOrNeverAnswersFailsTheConnect() throws Exception {
        engine = new FakeGrpcEngine(true);
        engine.responder = m -> FakeGrpcEngine.error(m, "hello", "INVALID");
        var t = transport("key", Duration.ofSeconds(2));
        assertThatThrownBy(() -> t.receive(TOPICS, 1, LEASE, Duration.ZERO)).isInstanceOf(RemoteTransportException.class)
                .hasMessageContaining("INVALID");
        engine.responder = m -> null;
        assertThatThrownBy(() -> t.receive(TOPICS, 1, LEASE, Duration.ZERO))
                .isInstanceOfSatisfying(RemoteTransportException.class, e -> {
                    assertThat(e.retryable()).isTrue();
                    assertThat(e.getMessage()).contains("did not answer");
                });
    }

    @Test
    void aReplyTheEngineDoesNotAnswerTimesOutRetryably() throws Exception {
        engine = new FakeGrpcEngine(true);
        var t = transport("key", Duration.ofMillis(200));
        t.receive(TOPICS, 1, LEASE, Duration.ZERO);
        engine.responder = m -> null;
        var task = new RemoteTask("t1", "p", "wf", "step", "step", "greetings", List.of(), 1, 1, "lt", null);
        assertThatThrownBy(() -> t.complete(task, List.of())).isInstanceOfSatisfying(RemoteTransportException.class,
                e -> assertThat(e.retryable()).isTrue());
    }

    @Test
    void aBufferedTaskIsKeptWhateverTheEngineClockSaysAndDroppedOnceItsLeaseRanOutHere() throws Exception {
        var t = connected();
        // The engine's clock four minutes behind this one: its deadline is already past here, the lease is not.
        engine.push(FakeGrpcEngine.task("skewed", 1).toBuilder().setDeadline(Instant.now().minusSeconds(240).toString()).build());
        engine.push(FakeGrpcEngine.task("odd", 1).toBuilder().setDeadline("not a date").build());
        engine.push(FakeGrpcEngine.task("new", 1).toBuilder().clearAttempt().setDeadline("").setVariablesJson("").build());
        Thread.sleep(200);
        var tasks = t.receive(TOPICS, 3, LEASE, Duration.ofSeconds(1));
        assertThat(tasks).extracting(RemoteTask::id).containsExactly("skewed", "odd", "new");
        assertThat(tasks.get(2).attempt()).isNull();
        assertThat(tasks.get(2).deadline()).isNull();

        // Pushed under a 100 ms lease and left in the buffer longer than that: the engine has re-offered it.
        assertThat(t.receive(TOPICS, 3, Duration.ofMillis(100), Duration.ZERO)).isEmpty();
        engine.push(FakeGrpcEngine.task("late", 1));
        Thread.sleep(300);
        assertThat(t.receive(TOPICS, 3, Duration.ofMillis(100), Duration.ofMillis(50))).isEmpty();
    }

    @Test
    void reportsGoOutOnTheStream() throws Exception {
        var t = connected();
        var task = new RemoteTask("t1", "p", "wf", "step", "step", "greetings", List.of(), 2, 1, "lt", null);
        assertThat(t.log(task, MessageType.Warning, "slow gateway")).isEqualTo(ReplyOutcome.ACCEPTED);
        t.log(task, MessageType.Error, "boom");
        t.log(task, null, "plain");
        assertThat(t.resource(task, "invoice", "https://files/inv.pdf")).isEqualTo(ReplyOutcome.ACCEPTED);
        assertThat(t.variables(task, List.of(new Variable("progress", "50")))).isEqualTo(ReplyOutcome.ACCEPTED);
        var logs = engine.of(WorkerMessage.KindCase.LOG);
        assertThat(logs).extracting(m -> m.getLog().getLevel()).containsExactly(Log.Level.WARNING, Log.Level.ERROR, Log.Level.INFO);
        assertThat(logs.getFirst().getLog().getAttempt()).isEqualTo(2);
        assertThat(engine.of(WorkerMessage.KindCase.RESOURCE).getFirst().getResource().getUrl()).isEqualTo("https://files/inv.pdf");
        assertThat(engine.of(WorkerMessage.KindCase.VARIABLES).getFirst().getVariables().getVariablesJson())
                .isEqualTo("{\"progress\":\"50\"}");

        engine.responder = m -> FakeGrpcEngine.error(m, "log", "STALE_ATTEMPT");
        assertThat(t.log(task, MessageType.Info, "late")).isEqualTo(ReplyOutcome.GONE);
        engine.responder = m -> FakeGrpcEngine.error(m, "resource", "INVALID");
        assertThatThrownBy(() -> t.resource(task, "x", "ftp://x")).isInstanceOfSatisfying(RemoteTransportException.class,
                e -> assertThat(e.retryable()).isFalse());
    }

    @Test
    void closingEndsTheStreamAndLaterCallsAreRefused() throws Exception {
        var t = connected();
        t.close();
        await().atMost(Duration.ofSeconds(2)).until(() -> engine.received.contains(WorkerMessage.getDefaultInstance()));
        assertThatThrownBy(() -> t.receive(TOPICS, 1, LEASE, Duration.ZERO)).isInstanceOf(RemoteTransportException.class);
        transport = null;
    }

    /**
     * gRPC's own limit (4 MiB) is under what a task may carry; the default here is the engine's. A message over
     * the limit is not sent — it would break the stream, and again after every reconnect — but refused as invalid.
     */
    @Test
    void theMessageSizeDefaultsToTheEnginesAndALargerMessageIsRefusedBeforeItBreaksTheStream() throws Exception {
        assertThat(new GrpcStreamTransport.Config("e:1", false, null, null, "w", 1, null, null).maxMessageSize())
                .isEqualTo(16 * 1024 * 1024);
        engine = new FakeGrpcEngine(true);
        transport = new GrpcStreamTransport(new GrpcStreamTransport.Config("in-process", false, "key", Map.of(),
                "w-grpc", 3, Duration.ofSeconds(2), Duration.ofSeconds(2), 10_000), engine.channel(), true);
        assertThat(transport.receive(TOPICS, 3, LEASE, Duration.ZERO)).isEmpty();
        var task = new RemoteTask("t1", "p", "wf", "step", "step", "greetings", List.of(), 4, 1, "lt", null);

        assertThatThrownBy(() -> transport.complete(task, List.of(new Variable("blob", "x".repeat(20_000)))))
                .isInstanceOfSatisfying(RemoteTransportException.class, e -> {
                    assertThat(e.invalid()).isTrue();
                    assertThat(e.retryable()).isFalse();
                    assertThat(e.getMessage()).contains("over the 10000 byte limit").contains("grpc.max-message-size");
                });
        assertThat(engine.of(WorkerMessage.KindCase.COMPLETE)).isEmpty();
        assertThat(transport.complete(task, List.of(new Variable("ok", "1")))).isEqualTo(ReplyOutcome.ACCEPTED);
    }

    @Test
    void aTargetIsRequired() {
        assertThatThrownBy(() -> new GrpcStreamTransport.Config(" ", false, null, null, "w", 0, null, null))
                .hasMessageContaining("grpc.target");
        var config = new GrpcStreamTransport.Config(" localhost:9095 ", true, null, null, "w", 0, null, null);
        assertThat(config.target()).isEqualTo("localhost:9095");
        assertThat(config.maxTasks()).isEqualTo(1);
        var owned = new GrpcStreamTransport(config);
        assertThat(owned.describe()).isEqualTo("gRPC stream to localhost:9095 (TLS)");
        owned.close();
    }
}
