package io.mateu.workflow.e2e;

import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.stub.MetadataUtils;
import io.grpc.stub.StreamObserver;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.e2e.support.E2eConfig;
import io.mateu.workflow.e2e.support.E2eTestApplication;
import io.mateu.workflow.e2e.support.TestWorker;
import io.mateu.workflow.grpcworkers.GrpcWorkersServer;
import io.mateu.workflow.worker.api.TaskHandler;
import io.mateu.workflow.worker.api.TaskRegistration;
import io.mateu.workflow.worker.api.WorkerApiAutoConfiguration;
import io.mateu.workflow.worker.grpc.Complete;
import io.mateu.workflow.worker.grpc.EngineMessage;
import io.mateu.workflow.worker.grpc.Fail;
import io.mateu.workflow.worker.grpc.Hello;
import io.mateu.workflow.worker.grpc.WorkerMessage;
import io.mateu.workflow.worker.grpc.WorkerStreamGrpc;
import io.mateu.workflow.worker.remote.RemoteWorkerLifecycle;
import io.mateu.workflow.worker.remote.WorkerRemoteAutoConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Workers over gRPC against a real engine (embedded, memory): the {@code charge} step of {@code http-worker}
 * (topic {@code http-payments}) is pushed over the engine's gRPC worker door, the next step ({@code ship}) is
 * the embedded test worker's — a process that completes went through both. Once with a raw stub (what a
 * non-JVM worker does), once with worker-remote's {@code delivery=grpc} in a separate Spring context.
 */
@SpringBootTest(classes = E2eTestApplication.class, properties = {
        "workflow.workers.http.enabled=true",
        "workflow.workers.http.topics=http-payments",
        "workflow.workers.http.api-keys.grpc=grpc-key",
        "workflow.workers.http.poll-interval=200ms",
        "workflow.workers.grpc.enabled=true",
        "workflow.workers.grpc.port=0",
})
@Import(E2eConfig.class)
class GrpcWorkerE2eTest extends AbstractE2eTest {

    public record ChargeIn(String amount) {
    }

    public record ChargeOut(String chargeId, int cents) {
    }

    /** The remote worker application: the task registration and nothing of the engine. */
    @ImportAutoConfiguration({WorkerApiAutoConfiguration.class, WorkerRemoteAutoConfiguration.class})
    static class RemoteWorkerApplication {
        @Bean
        TaskRegistration<ChargeIn, ChargeOut> charge() {
            return new TaskRegistration<>("charge", 1, "http-payments", ChargeIn.class, ChargeOut.class,
                    (TaskHandler<ChargeIn, ChargeOut>) (input, context) ->
                            new ChargeOut("ch-" + input.amount(), Integer.parseInt(input.amount()) * 100));
        }
    }

    @Autowired GrpcWorkersServer server;

    private final List<AutoCloseable> closing = new ArrayList<>();

    @AfterEach
    void close() throws Exception {
        for (var closeable : closing.reversed()) {
            closeable.close();
        }
    }

    /** A raw worker stream. */
    final class Stream implements StreamObserver<EngineMessage> {
        final List<EngineMessage> received = new CopyOnWriteArrayList<>();
        final CompletableFuture<Status> ended = new CompletableFuture<>();
        final AtomicLong ids = new AtomicLong();
        final StreamObserver<WorkerMessage> out;

        Stream(String key) {
            ManagedChannel channel = NettyChannelBuilder.forAddress("localhost", server.port()).usePlaintext().build();
            closing.add(channel::shutdownNow);
            var metadata = new Metadata();
            if (key != null) {
                metadata.put(Metadata.Key.of("x-api-key", Metadata.ASCII_STRING_MARSHALLER), key);
            }
            out = WorkerStreamGrpc.newStub(channel).withInterceptors(MetadataUtils.newAttachHeadersInterceptor(metadata))
                    .connect(this);
        }

        synchronized void send(WorkerMessage.Builder message) {
            out.onNext(message.setRequestId(ids.incrementAndGet()).build());
        }

        List<io.mateu.workflow.worker.grpc.Task> tasks() {
            return received.stream().filter(EngineMessage::hasTask).map(EngineMessage::getTask).toList();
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

    private Stream hello(int maxTasks) {
        var stream = new Stream("grpc-key");
        stream.send(WorkerMessage.newBuilder().setHello(Hello.newBuilder().setWorkerId("raw-grpc")
                .addTopics("http-payments").setMaxTasks(maxTasks).setLeaseMs(30_000)));
        closing.add(() -> stream.out.onCompleted());
        return stream;
    }

    @Test
    void aTaskPushedOverGrpcAndCompletedOnTheStreamCompletesTheProcess() {
        worker.on("ship", TestWorker.succeed());
        var stream = hello(1);
        createProcess("http-worker", "grpc-1", new Variable("amount", "9"));

        await().atMost(Duration.ofSeconds(10)).until(() -> stream.tasks().size() == 1);
        var task = stream.tasks().getFirst();
        assertThat(task.getStepId()).isEqualTo("charge");
        assertThat(task.getVariablesJson()).contains("\"amount\":\"9\"");
        await().atMost(Duration.ofSeconds(5)).until(() -> "raw-grpc".equals(step("grpc-1", "charge").getWorkerId()));

        stream.send(WorkerMessage.newBuilder().setComplete(Complete.newBuilder().setTaskId(task.getId())
                .setAttempt(task.getAttempt()).setVariablesJson("{\"chargeId\":\"ch-9\",\"cents\":900}")));
        await().atMost(Duration.ofSeconds(10)).until(() -> process("grpc-1").getStatus() == ProcessStatus.COMPLETED);
        var shipped = worker.received().stream().filter(r -> r.stepId().equals("ship")).findFirst().orElseThrow();
        assertThat(shipped.variables()).contains(new Variable("chargeId", "ch-9"), new Variable("cents", "900"));
    }

    @Test
    void maxTasksBoundsWhatTheStreamHolds() {
        worker.on("ship", TestWorker.succeed());
        var stream = hello(2);
        for (var i = 1; i <= 4; i++) {
            createProcess("http-worker", "grpc-flow-" + i, new Variable("amount", String.valueOf(i)));
        }
        await().atMost(Duration.ofSeconds(10)).until(() -> stream.tasks().size() == 2);
        await().pollDelay(Duration.ofSeconds(1)).until(() -> true);
        assertThat(stream.tasks()).as("two credits, two tasks").hasSize(2);

        var first = stream.tasks().getFirst();
        stream.send(WorkerMessage.newBuilder().setComplete(Complete.newBuilder().setTaskId(first.getId())
                .setAttempt(first.getAttempt())));
        await().atMost(Duration.ofSeconds(10)).until(() -> stream.tasks().size() == 3);
        await().pollDelay(Duration.ofMillis(500)).until(() -> true);
        assertThat(stream.tasks()).hasSize(3);
    }

    @Test
    void aNonRetryableFailOnTheStreamFailsTheStep() {
        var stream = hello(1);
        createProcess("http-worker", "grpc-fail", new Variable("amount", "5"));
        await().atMost(Duration.ofSeconds(10)).until(() -> stream.tasks().size() == 1);
        var task = stream.tasks().getFirst();
        stream.send(WorkerMessage.newBuilder().setFail(Fail.newBuilder().setTaskId(task.getId())
                .setAttempt(task.getAttempt()).setCode("CARD_INVALID").setMessage("the card number is wrong")
                .setRetryable(false)));
        await().atMost(Duration.ofSeconds(10)).until(() -> process("grpc-fail").getStatus() == ProcessStatus.ERROR);
        assertThat(errorsOf("grpc-fail")).anySatisfy(error -> assertThat(error).contains("CARD_INVALID: the card number is wrong"));
    }

    @Test
    void aStreamWithoutTheKeyIsRefused() throws Exception {
        var stream = new Stream(null);
        stream.send(WorkerMessage.newBuilder().setHello(Hello.newBuilder().setWorkerId("x").addTopics("http-payments")));
        assertThat(stream.ended.get(10, TimeUnit.SECONDS).getCode()).isEqualTo(Status.Code.UNAUTHENTICATED);
    }

    @Test
    void workerRemoteWithGrpcDeliveryServesTheStep() {
        worker.on("ship", TestWorker.succeed());
        ConfigurableApplicationContext context = new SpringApplicationBuilder(RemoteWorkerApplication.class)
                .web(WebApplicationType.NONE)
                .properties(
                        "spring.config.name=remote-worker-grpc-e2e",
                        "eventconductor.worker.remote.delivery=grpc",
                        "eventconductor.worker.remote.grpc.target=localhost:" + server.port(),
                        "eventconductor.worker.remote.api-key=grpc-key",
                        "eventconductor.worker.remote.wait=2s",
                        "eventconductor.worker.remote.lease=10s",
                        "eventconductor.worker.remote.backoff-initial=100ms",
                        "eventconductor.worker.remote.backoff-max=500ms",
                        "eventconductor.worker.remote.shutdown-grace=2s")
                .run();
        closing.add(context);
        assertThat(context.getBean(RemoteWorkerLifecycle.class).worker().settings().topics())
                .containsExactly("http-payments");

        createProcess("http-worker", "grpc-remote", new Variable("amount", "42"));

        await().atMost(Duration.ofSeconds(15)).until(() -> process("grpc-remote").getStatus() == ProcessStatus.COMPLETED);
        var shipped = worker.received().stream().filter(r -> r.stepId().equals("ship")).findFirst().orElseThrow();
        assertThat(shipped.variables()).contains(new Variable("chargeId", "ch-42"), new Variable("cents", "4200"));
        assertThat(worker.invocationsOf("charge")).isZero();
    }

    /**
     * gRPC's own inbound limit is 4 MiB; a task may carry 8 MiB of variables. Such a task never reached a
     * worker-remote worker and broke its stream at every redelivery; the client's limit now matches the engine's.
     */
    @Test
    void workerRemoteWithGrpcDeliveryTakesATaskOverGrpcsDefaultFourMegabytes() {
        worker.on("ship", TestWorker.succeed());
        ConfigurableApplicationContext context = new SpringApplicationBuilder(RemoteWorkerApplication.class)
                .web(WebApplicationType.NONE)
                .properties(
                        "spring.config.name=remote-worker-grpc-e2e",
                        "eventconductor.worker.remote.delivery=grpc",
                        "eventconductor.worker.remote.grpc.target=localhost:" + server.port(),
                        "eventconductor.worker.remote.api-key=grpc-key",
                        "eventconductor.worker.remote.wait=2s",
                        "eventconductor.worker.remote.lease=10s",
                        "eventconductor.worker.remote.backoff-initial=100ms",
                        "eventconductor.worker.remote.backoff-max=500ms",
                        "eventconductor.worker.remote.shutdown-grace=2s")
                .run();
        closing.add(context);

        // Within the engine's input limits: five variables of a megabyte each, five megabytes in all.
        var big = "x".repeat(1_000_000);
        createProcess("http-worker", "grpc-big", new Variable("amount", "7"), new Variable("d1", big),
                new Variable("d2", big), new Variable("d3", big), new Variable("d4", big), new Variable("d5", big));

        await().atMost(Duration.ofSeconds(20)).until(() -> process("grpc-big").getStatus() == ProcessStatus.COMPLETED);
        assertThat(logsOf("grpc-big")).noneMatch(line -> line.contains("redelivered"));
    }

    /** A completion over the engine's input limits is answered REJECTED, and the engine fails the task itself. */
    @Test
    void aCompletionOverTheInputLimitsIsRejectedOnTheStreamAndFailsTheStep() {
        var stream = hello(1);
        createProcess("http-worker", "grpc-oversized", new Variable("amount", "9"));
        await().atMost(Duration.ofSeconds(10)).until(() -> stream.tasks().size() == 1);
        var task = stream.tasks().getFirst();

        stream.send(WorkerMessage.newBuilder().setComplete(Complete.newBuilder().setTaskId(task.getId())
                .setAttempt(task.getAttempt()).setVariablesJson("{\"blob\":\"" + "x".repeat(1_100_000) + "\"}")));

        await().atMost(Duration.ofSeconds(10)).until(() -> stream.received.stream().anyMatch(EngineMessage::hasError));
        var error = stream.received.stream().filter(EngineMessage::hasError).findFirst().orElseThrow().getError();
        assertThat(error.getCode()).isEqualTo("REJECTED");
        assertThat(error.getMessage()).contains("variable 'blob'");
        await().atMost(Duration.ofSeconds(10)).until(() -> process("grpc-oversized").getStatus() == ProcessStatus.ERROR);
        assertThat(errorsOf("grpc-oversized")).anySatisfy(line -> assertThat(line).contains("WORKER_REPLY_REJECTED"));
    }
}
