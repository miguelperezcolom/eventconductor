package io.mateu.workflow.grpcworkers;

import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.stub.MetadataUtils;
import io.grpc.stub.StreamObserver;
import io.mateu.workflow.application.httpworkers.HttpTask;
import io.mateu.workflow.application.httpworkers.HttpTaskService;
import io.mateu.workflow.application.httpworkers.HttpTaskSignal;
import io.mateu.workflow.application.httpworkers.HttpTaskWaiters;
import io.mateu.workflow.application.httpworkers.HttpWorkerMetrics;
import io.mateu.workflow.ddd.DomainEvent;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.TaskLogEmitted;
import io.mateu.workflow.dtos.events.integration.TaskResourceCreated;
import io.mateu.workflow.dtos.events.integration.TaskStatus;
import io.mateu.workflow.dtos.events.integration.TaskStatusChanged;
import io.mateu.workflow.infra.config.HttpWorkersProperties;
import io.mateu.workflow.infra.config.MessageApiProperties;
import io.mateu.workflow.infra.out.memory.InMemoryHttpTaskQueue;
import io.mateu.workflow.worker.grpc.Release;
import io.mateu.workflow.worker.grpc.Stopping;
import io.mateu.workflow.worker.grpc.Complete;
import io.mateu.workflow.worker.grpc.EngineMessage;
import io.mateu.workflow.worker.grpc.Fail;
import io.mateu.workflow.worker.grpc.Heartbeat;
import io.mateu.workflow.worker.grpc.Hello;
import io.mateu.workflow.worker.grpc.Log;
import io.mateu.workflow.worker.grpc.Resource;
import io.mateu.workflow.worker.grpc.Variables;
import io.mateu.workflow.worker.grpc.WorkerMessage;
import io.mateu.workflow.worker.grpc.WorkerStreamGrpc;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * The gRPC door over the real HTTP worker queue, service and long-poll dispatcher (in memory), through a real
 * server on a free port.
 */
class GrpcWorkersServerTest {

    final InMemoryHttpTaskQueue queue = new InMemoryHttpTaskQueue();
    final List<DomainEvent> published = new CopyOnWriteArrayList<>();
    final HttpTaskSignal signal = new HttpTaskSignal();
    final HttpWorkersProperties workers = new HttpWorkersProperties();
    final MessageApiProperties api = new MessageApiProperties();
    final GrpcWorkersProperties properties = new GrpcWorkersProperties();
    final List<ManagedChannel> channels = new ArrayList<>();

    HttpTaskService service;
    HttpTaskWaiters waiters;
    WorkerStreamService streams;
    GrpcWorkersServer server;

    @BeforeEach
    void start() {
        workers.setEnabled(true);
        workers.setTopics(List.of("payments"));
        workers.getApiKeys().put("payments-worker", "secret");
        workers.setPollInterval(Duration.ofMillis(100));
        workers.setMaxWait(Duration.ofSeconds(2));
        api.setApiKey("engine-key");
        properties.setEnabled(true);
        properties.setPort(0);
        properties.setMaxStreams(3);
        service = new HttpTaskService(queue, published::add, HttpWorkerMetrics.none(), Clock.systemUTC());
        waiters = new HttpTaskWaiters(service, signal, HttpWorkerMetrics.none(),
                new HttpTaskWaiters.Settings(workers.getMaxWaiting(), workers.getPollInterval()));
        waiters.start();
        streams = new WorkerStreamService(service, waiters, workers, properties.getMaxStreams());
        server = new GrpcWorkersServer(properties, streams, new GrpcWorkerAuthInterceptor(workers, api));
        server.start();
    }

    @AfterEach
    void stop() {
        channels.forEach(ManagedChannel::shutdownNow);
        server.stop();
        waiters.stop();
        service.close();
    }

    /** A worker's end of a stream: what the engine sent, and how the stream ended. */
    final class Worker implements StreamObserver<EngineMessage> {
        final List<EngineMessage> received = new CopyOnWriteArrayList<>();
        final CompletableFuture<Status> ended = new CompletableFuture<>();
        final AtomicLong ids = new AtomicLong();
        StreamObserver<WorkerMessage> out;

        Worker(String key) {
            var channel = NettyChannelBuilder.forAddress("localhost", server.port()).usePlaintext().build();
            channels.add(channel);
            var metadata = new Metadata();
            if (key != null) {
                metadata.put(GrpcWorkerAuthInterceptor.API_KEY, key);
            }
            out = WorkerStreamGrpc.newStub(channel)
                    .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(metadata)).connect(this);
        }

        long send(WorkerMessage.Builder message) {
            var id = ids.incrementAndGet();
            synchronized (this) {
                out.onNext(message.setRequestId(id).build());
            }
            return id;
        }

        Worker hello(int maxTasks, long leaseMs) {
            send(WorkerMessage.newBuilder().setHello(Hello.newBuilder().setWorkerId("w-1").addTopics("payments")
                    .setMaxTasks(maxTasks).setLeaseMs(leaseMs)));
            await().atMost(Duration.ofSeconds(5)).until(() -> answer(1) != null);
            return this;
        }

        List<io.mateu.workflow.worker.grpc.Task> tasks() {
            return received.stream().filter(EngineMessage::hasTask).map(EngineMessage::getTask).toList();
        }

        EngineMessage answer(long requestId) {
            for (var message : received) {
                var id = message.hasAck() ? message.getAck().getRequestId()
                        : message.hasError() ? message.getError().getRequestId()
                        : message.hasCancelled() ? message.getCancelled().getRequestId() : -1;
                if (id == requestId) {
                    return message;
                }
            }
            return null;
        }

        EngineMessage call(WorkerMessage.Builder message) {
            var id = send(message);
            await().atMost(Duration.ofSeconds(5)).until(() -> answer(id) != null);
            return answer(id);
        }

        @Override
        public void onNext(EngineMessage value) {
            received.add(value);
        }

        @Override
        public void onError(Throwable t) {
            ended.complete(Status.fromThrowable(t));
        }

        @Override
        public void onCompleted() {
            ended.complete(Status.OK);
        }
    }

    HttpTask enqueue(String id) {
        var task = HttpTask.queued(id, "p-" + id, "wf", "charge", "charge", "payments",
                List.of(new Variable("amount", "9")), 1, LocalDateTime.now(Clock.systemUTC()));
        queue.offer(task);
        signal.raise();
        return task;
    }

    @Test
    void withoutAValidKeyTheStreamIsRefused() throws Exception {
        for (var key : new String[]{null, "wrong"}) {
            var worker = new Worker(key);
            worker.send(WorkerMessage.newBuilder().setHello(Hello.newBuilder().setWorkerId("w").addTopics("payments")));
            var status = worker.ended.get(5, TimeUnit.SECONDS);
            assertThat(status.getCode()).isEqualTo(Status.Code.UNAUTHENTICATED);
            assertThat(status.getDescription()).contains("x-api-key");
        }
        assertThat(new Worker("engine-key").hello(1, 0).answer(1).getAck().getKind()).isEqualTo("hello");
    }

    @Test
    void tasksArePushedWithinTheCreditAndACompletionReachesTheEngine() {
        for (var i = 1; i <= 5; i++) {
            enqueue("t" + i);
        }
        var worker = new Worker("secret").hello(2, 30_000);
        await().atMost(Duration.ofSeconds(5)).until(() -> worker.tasks().size() == 2);
        await().pollDelay(Duration.ofMillis(500)).until(() -> true);
        assertThat(worker.tasks()).as("never more than max_tasks leased and unanswered").hasSize(2);

        var task = worker.tasks().getFirst();
        assertThat(task.getId()).isEqualTo("t1");
        assertThat(task.getAttempt()).isEqualTo(1);
        assertThat(task.getDelivery()).isEqualTo(1);
        assertThat(task.getVariablesJson()).isEqualTo("{\"amount\":\"9\"}");
        assertThat(task.getLeaseToken()).isNotBlank();
        assertThat(task.getDeadline()).endsWith("Z");
        assertThat(queue.find("t1").orElseThrow().workerId()).isEqualTo("w-1");

        var stale = worker.call(WorkerMessage.newBuilder().setComplete(Complete.newBuilder().setTaskId("t1").setAttempt(7)));
        assertThat(stale.getError().getCode()).isEqualTo("STALE_ATTEMPT");
        await().pollDelay(Duration.ofMillis(300)).until(() -> true);
        assertThat(worker.tasks()).as("a refused stale reply is not the task's end").hasSize(2);

        var done = worker.call(WorkerMessage.newBuilder().setComplete(Complete.newBuilder().setTaskId("t1").setAttempt(1)
                .setVariablesJson("{\"chargeId\":\"ch-1\",\"n\":3,\"tags\":[\"a\"]}")));
        assertThat(done.getAck().getKind()).isEqualTo("complete");
        assertThat(done.getAck().getTaskId()).isEqualTo("t1");
        var completed = published.stream().filter(TaskStatusChanged.class::isInstance).map(TaskStatusChanged.class::cast)
                .filter(e -> e.status() == TaskStatus.COMPLETED).findFirst().orElseThrow();
        assertThat(completed.variables()).contains(new Variable("chargeId", "ch-1"), new Variable("n", "3"),
                new Variable("tags", "[\"a\"]"));
        await().atMost(Duration.ofSeconds(5)).until(() -> worker.tasks().size() == 3);
        assertThat(worker.tasks().get(2).getId()).isEqualTo("t3");

        var again = worker.call(WorkerMessage.newBuilder().setComplete(Complete.newBuilder().setTaskId("t1").setAttempt(1)));
        assertThat(again.getError().getCode()).isEqualTo("NOT_FOUND");
        var malformed = worker.call(WorkerMessage.newBuilder().setComplete(Complete.newBuilder().setTaskId("t2").setAttempt(1)
                .setVariablesJson("[1,2]")));
        assertThat(malformed.getError().getCode()).isEqualTo("INVALID");
        var unreadable = worker.call(WorkerMessage.newBuilder().setComplete(Complete.newBuilder().setTaskId("t2").setAttempt(1)
                .setVariablesJson("{nope")));
        assertThat(unreadable.getError().getCode()).isEqualTo("INVALID");
    }

    @Test
    void aFailureIsLoggedAndFailsTheStep() {
        enqueue("t1");
        var worker = new Worker("secret").hello(1, 30_000);
        await().atMost(Duration.ofSeconds(5)).until(() -> worker.tasks().size() == 1);
        var answer = worker.call(WorkerMessage.newBuilder().setFail(Fail.newBuilder().setTaskId("t1").setAttempt(1)
                .setCode("CARD_INVALID").setMessage("the card number is wrong").setRetryable(false)));
        assertThat(answer.getAck().getKind()).isEqualTo("fail");
        assertThat(published).anySatisfy(e -> assertThat(e).isInstanceOfSatisfying(TaskLogEmitted.class,
                log -> assertThat(log.toString()).contains("CARD_INVALID: the card number is wrong")));
        assertThat(published).anySatisfy(e -> assertThat(e).isInstanceOfSatisfying(TaskStatusChanged.class,
                status -> assertThat(status.status()).isEqualTo(TaskStatus.ERROR)));
        assertThat(queue.find("t1")).isEmpty();
    }

    @Test
    void heartbeatsExtendTheLeaseAndTellOfACancellation() {
        enqueue("t1");
        var worker = new Worker("secret").hello(1, 30_000);
        await().atMost(Duration.ofSeconds(5)).until(() -> worker.tasks().size() == 1);
        var task = worker.tasks().getFirst();

        var beat = worker.call(WorkerMessage.newBuilder().setHeartbeat(Heartbeat.newBuilder().setTaskId("t1")
                .setLeaseToken(task.getLeaseToken()).setExtendMs(60_000)));
        assertThat(beat.getAck().getKind()).isEqualTo("heartbeat");
        assertThat(beat.getAck().getDeadline()).isGreaterThan(task.getDeadline());

        var lost = worker.call(WorkerMessage.newBuilder().setHeartbeat(Heartbeat.newBuilder().setTaskId("t1")
                .setLeaseToken("someone-else")));
        assertThat(lost.getError().getCode()).isEqualTo("LEASE_LOST");
        var invalid = worker.call(WorkerMessage.newBuilder().setHeartbeat(Heartbeat.newBuilder().setTaskId("t1")));
        assertThat(invalid.getError().getCode()).isEqualTo("INVALID");

        queue.cancel("t1", LocalDateTime.now(Clock.systemUTC()));
        var cancelled = worker.call(WorkerMessage.newBuilder().setHeartbeat(Heartbeat.newBuilder().setTaskId("t1")
                .setLeaseToken(task.getLeaseToken())));
        assertThat(cancelled.getCancelled().getTaskId()).isEqualTo("t1");
    }

    @Test
    void aLeaseThatRunsOutFreesTheCreditAndTheTaskIsRedelivered() {
        enqueue("t1");
        var worker = new Worker("secret").hello(1, 1_000);
        await().atMost(Duration.ofSeconds(5)).until(() -> worker.tasks().size() == 1);
        await().atMost(Duration.ofSeconds(10)).until(() -> worker.tasks().size() == 2);
        var again = worker.tasks().get(1);
        assertThat(again.getId()).isEqualTo("t1");
        assertThat(again.getDelivery()).isEqualTo(2);
        assertThat(again.getAttempt()).isEqualTo(1);
    }

    @Test
    void aWorkerThatSaysItIsStoppingIsGivenNoMoreAndWhatItReleasesGoesToAnotherAtOnce() {
        enqueue("t1");
        var leaving = new Worker("secret").hello(2, 60_000); // room for one more: an activation waits
        await().atMost(Duration.ofSeconds(10)).until(() -> leaving.tasks().size() == 1);
        assertThat(leaving.call(WorkerMessage.newBuilder().setStopping(Stopping.getDefaultInstance())).getAck().getKind())
                .isEqualTo("stopping");
        await().atMost(Duration.ofSeconds(10)).until(() -> waiters.waitingCount() == 0);

        enqueue("t2");
        await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(10)).until(() -> leaving.tasks().size() == 1);
        assertThat(leaving.call(WorkerMessage.newBuilder().setRelease(Release.newBuilder().setTaskId("t9")))
                .getError().getCode()).isEqualTo("INVALID");
        assertThat(leaving.call(WorkerMessage.newBuilder().setRelease(Release.newBuilder().setTaskId("t1")
                .setLeaseToken(leaving.tasks().getFirst().getLeaseToken()))).getAck().getKind()).isEqualTo("release");

        var other = new Worker("secret").hello(2, 60_000); // well before the lease of a minute
        await().atMost(Duration.ofSeconds(20)).until(() -> other.tasks().size() == 2);
        assertThat(other.tasks()).extracting(io.mateu.workflow.worker.grpc.Task::getId).containsExactlyInAnyOrder("t1", "t2");
    }

    /** A silent worker may be a lost one: its next tasks wait until it says something. */
    @Test
    void aWorkerWhoseLeaseRunsOutInSilenceIsGivenNoMoreUntilItSpeaks() {
        server.stop();
        streams = new WorkerStreamService(service, waiters, workers, 3, Duration.ofSeconds(60));
        server = new GrpcWorkersServer(properties, streams, new GrpcWorkerAuthInterceptor(workers, api));
        server.start();
        enqueue("t1");
        var worker = new Worker("secret").hello(2, 1_000);
        await().atMost(Duration.ofSeconds(10)).until(() -> worker.tasks().size() == 1);
        await().pollDelay(Duration.ofSeconds(4)).atMost(Duration.ofSeconds(10)).until(() -> true);
        assertThat(worker.tasks()).as("not given again to the one that let it run out").hasSize(1);

        var other = new Worker("secret").hello(1, 30_000);
        await().atMost(Duration.ofSeconds(10)).until(() -> other.tasks().size() == 1);
        enqueue("t2");
        assertThat(worker.call(WorkerMessage.newBuilder().setHeartbeat(Heartbeat.newBuilder().setTaskId("t1")
                .setLeaseToken(worker.tasks().getFirst().getLeaseToken()))).getError().getCode()).isEqualTo("LEASE_LOST");
        await().atMost(Duration.ofSeconds(10)).until(() -> worker.tasks().size() == 2);
    }

    @Test
    void whenTheStreamEndsItsTasksGoToTheNextWorkerAfterTheirLease() throws Exception {
        enqueue("t1");
        var first = new Worker("secret").hello(1, 1_000);
        await().atMost(Duration.ofSeconds(5)).until(() -> first.tasks().size() == 1);
        first.out.onCompleted();
        assertThat(first.ended.get(5, TimeUnit.SECONDS).getCode()).isEqualTo(Status.Code.OK);
        await().atMost(Duration.ofSeconds(5)).until(() -> streams.streams() == 0);
        assertThat(waiters.waitingCount()).as("its activation was withdrawn").isZero();

        var second = new Worker("secret").hello(1, 30_000);
        await().atMost(Duration.ofSeconds(10)).until(() -> second.tasks().size() == 1);
        assertThat(second.tasks().getFirst().getDelivery()).isEqualTo(2);
    }

    @Test
    void logLinesResourcesAndVariablesReachTheEngineWhileTheTaskRuns() {
        enqueue("t1");
        var worker = new Worker("secret").hello(1, 30_000);
        await().atMost(Duration.ofSeconds(5)).until(() -> worker.tasks().size() == 1);
        assertThat(worker.call(WorkerMessage.newBuilder().setLog(Log.newBuilder().setTaskId("t1").setAttempt(1)
                .setLevel(Log.Level.WARNING).setMessage("slow gateway"))).getAck().getKind()).isEqualTo("log");
        worker.call(WorkerMessage.newBuilder().setLog(Log.newBuilder().setTaskId("t1").setAttempt(1)
                .setLevel(Log.Level.ERROR).setMessage("retrying")));
        worker.call(WorkerMessage.newBuilder().setLog(Log.newBuilder().setTaskId("t1").setAttempt(1).setMessage("plain")));
        assertThat(worker.call(WorkerMessage.newBuilder().setResource(Resource.newBuilder().setTaskId("t1").setAttempt(1)
                .setName("invoice").setUrl("https://files.example.com/i.pdf"))).getAck().getKind()).isEqualTo("resource");
        assertThat(worker.call(WorkerMessage.newBuilder().setVariables(Variables.newBuilder().setTaskId("t1").setAttempt(1)
                .setVariablesJson("{\"progress\":50}"))).getAck().getKind()).isEqualTo("variables");

        var logs = published.stream().filter(TaskLogEmitted.class::isInstance).map(Object::toString).toList();
        assertThat(String.join("\n", logs)).contains("Warning").contains("slow gateway").contains("retrying").contains("plain");
        assertThat(published).anySatisfy(e -> assertThat(e).isInstanceOf(TaskResourceCreated.class));
        assertThat(published).anySatisfy(e -> assertThat(e).isInstanceOfSatisfying(TaskStatusChanged.class, status -> {
            assertThat(status.status()).isEqualTo(TaskStatus.RUNNING);
            assertThat(status.variables()).contains(new Variable("progress", "50"));
        }));

        assertThat(worker.call(WorkerMessage.newBuilder().setVariables(Variables.newBuilder().setTaskId("t1").setAttempt(1)))
                .getError().getCode()).isEqualTo("INVALID");
        assertThat(worker.call(WorkerMessage.newBuilder().setResource(Resource.newBuilder().setTaskId("t1").setAttempt(1)
                .setName("x").setUrl("ftp://nope"))).getError().getCode()).isEqualTo("INVALID");
        assertThat(worker.call(WorkerMessage.newBuilder().setLog(Log.newBuilder().setTaskId("t1").setAttempt(9)
                .setMessage("late"))).getError().getCode()).isEqualTo("STALE_ATTEMPT");
        assertThat(worker.call(WorkerMessage.newBuilder().setLog(Log.newBuilder().setTaskId("nope").setMessage("x")))
                .getError().getCode()).isEqualTo("NOT_FOUND");
        await().pollDelay(Duration.ofMillis(300)).until(() -> true);
        assertThat(worker.tasks()).as("reports never end the task or free its credit").hasSize(1);
        assertThat(queue.find("t1")).isPresent();

        var empty = worker.call(WorkerMessage.newBuilder());
        assertThat(empty.getError().getCode()).isEqualTo("INVALID");
        var twice = worker.call(WorkerMessage.newBuilder().setHello(Hello.newBuilder().setWorkerId("w").addTopics("payments")));
        assertThat(twice.getError().getKind()).isEqualTo("hello");
    }

    @Test
    void aStreamMustStartWithAValidHello() throws Exception {
        var early = new Worker("secret");
        early.send(WorkerMessage.newBuilder().setComplete(Complete.newBuilder().setTaskId("t1")));
        assertThat(early.ended.get(5, TimeUnit.SECONDS).getCode()).isEqualTo(Status.Code.FAILED_PRECONDITION);

        var anonymous = new Worker("secret");
        anonymous.send(WorkerMessage.newBuilder().setHello(Hello.newBuilder().addTopics("payments")));
        assertThat(anonymous.ended.get(5, TimeUnit.SECONDS).getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT);

        var topicless = new Worker("secret");
        topicless.send(WorkerMessage.newBuilder().setHello(Hello.newBuilder().setWorkerId("w").addTopics(" ")));
        assertThat(topicless.ended.get(5, TimeUnit.SECONDS).getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT);
    }

    @Test
    void streamsBeyondTheLimitAreRefusedAndShutdownEndsTheOpenOnes() throws Exception {
        var open = List.of(new Worker("secret").hello(1, 0), new Worker("secret").hello(1, 0),
                new Worker("secret").hello(1, 0));
        var extra = new Worker("secret");
        extra.send(WorkerMessage.newBuilder().setHello(Hello.newBuilder().setWorkerId("w").addTopics("payments")));
        assertThat(extra.ended.get(5, TimeUnit.SECONDS).getCode()).isEqualTo(Status.Code.RESOURCE_EXHAUSTED);
        assertThat(streams.streams()).isEqualTo(3);

        server.stop();
        for (var worker : open) {
            assertThat(worker.ended.get(5, TimeUnit.SECONDS).getCode()).isEqualTo(Status.Code.UNAVAILABLE);
        }
        assertThat(server.isRunning()).isFalse();
        assertThat(server.port()).isEqualTo(-1);
        assertThat(streams.connect(new io.grpc.stub.ServerCallStreamObserver<>() {
            @Override public boolean isCancelled() { return false; }
            @Override public void setOnCancelHandler(Runnable onCancelHandler) { }
            @Override public void setCompression(String compression) { }
            @Override public boolean isReady() { return true; }
            @Override public void setOnReadyHandler(Runnable onReadyHandler) { }
            @Override public void request(int count) { }
            @Override public void setMessageCompression(boolean enable) { }
            @Override public void disableAutoInboundFlowControl() { }
            @Override public void onNext(EngineMessage value) { }
            @Override public void onError(Throwable t) { assertThat(((StatusRuntimeException) t).getStatus().getCode())
                    .isEqualTo(Status.Code.UNAVAILABLE); }
            @Override public void onCompleted() { }
        })).isNotNull();
    }

    @Test
    void credentialsAreTheHttpWorkerApis() {
        var auth = new GrpcWorkerAuthInterceptor(workers, api);
        assertThat(auth.credential("secret")).isEqualTo("payments-worker");
        assertThat(auth.credential("engine-key")).isEqualTo("engine-api-key");
        assertThat(auth.credential(null)).isNull();
        assertThat(auth.credential("nope")).isNull();
        var open = new MessageApiProperties();
        open.setAllowAnonymous(true);
        assertThat(new GrpcWorkerAuthInterceptor(workers, open).credential(null)).isEqualTo("anonymous");
        var chain = new MessageApiProperties();
        chain.setSecuredByFilterChain(true);
        assertThat(new GrpcWorkerAuthInterceptor(workers, chain).credential(null))
                .as("Spring Security never sees the gRPC port").isNull();
    }
}
