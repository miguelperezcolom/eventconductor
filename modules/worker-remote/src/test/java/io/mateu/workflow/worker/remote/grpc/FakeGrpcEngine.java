package io.mateu.workflow.worker.remote.grpc;

import io.grpc.Grpc;
import io.grpc.InsecureServerCredentials;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.Status;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;
import io.mateu.workflow.worker.grpc.Ack;
import io.mateu.workflow.worker.grpc.EngineMessage;
import io.mateu.workflow.worker.grpc.Task;
import io.mateu.workflow.worker.grpc.WorkerMessage;
import io.mateu.workflow.worker.grpc.WorkerStreamGrpc;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

/** An in-process engine door: records what the worker sends, answers as told, pushes what the test says. */
final class FakeGrpcEngine implements AutoCloseable {

    static final Metadata.Key<String> API_KEY = Metadata.Key.of("x-api-key", Metadata.ASCII_STRING_MARSHALLER);
    static final Metadata.Key<String> GATEWAY = Metadata.Key.of("x-gateway-key", Metadata.ASCII_STRING_MARSHALLER);

    final String name = "fake-engine-" + UUID.randomUUID();
    final List<WorkerMessage> received = new CopyOnWriteArrayList<>();
    final List<String> keys = new CopyOnWriteArrayList<>();
    final List<String> gatewayKeys = new CopyOnWriteArrayList<>();
    volatile String requiredKey = "key";
    /** The answer to a message (null: none). Default: Ack everything. */
    volatile Function<WorkerMessage, EngineMessage> responder = FakeGrpcEngine::ack;
    private volatile StreamObserver<EngineMessage> stream;
    private final Server server;

    FakeGrpcEngine(boolean withService) throws Exception {
        this(withService, false);
    }

    /** {@code network}: on a free port ({@link #port()}) instead of in this process. */
    FakeGrpcEngine(boolean withService, boolean network) throws Exception {
        ServerBuilder<?> builder = network ? Grpc.newServerBuilderForPort(0, InsecureServerCredentials.create())
                : InProcessServerBuilder.forName(name);
        if (withService) {
            builder.addService(ServerInterceptors.intercept(new Service(), new Keys()));
        }
        server = builder.build().start();
    }

    int port() {
        return server.getPort();
    }

    ManagedChannel channel() {
        return InProcessChannelBuilder.forName(name).build();
    }

    List<WorkerMessage> of(WorkerMessage.KindCase kind) {
        return received.stream().filter(m -> m.getKindCase() == kind).toList();
    }

    void push(EngineMessage message) {
        var out = stream;
        synchronized (out) {
            out.onNext(message);
        }
    }

    void push(Task task) {
        push(EngineMessage.newBuilder().setTask(task).build());
    }

    void hangUp() {
        var out = stream;
        synchronized (out) {
            out.onError(Status.UNAVAILABLE.withDescription("node going away").asRuntimeException());
        }
    }

    boolean connected() {
        return stream != null;
    }

    static Task task(String id, int attempt) {
        return Task.newBuilder().setId(id).setProcessId("p-" + id).setWorkflowDefinitionId("wf").setStepId("step")
                .setTaskId("step").setTopic("greetings").setVariablesJson("{\"name\":\"Ana\",\"n\":3}")
                .setAttempt(attempt).setDelivery(1).setLeaseToken("lt-" + id)
                .setDeadline(Instant.now().plusSeconds(60).toString()).build();
    }

    static EngineMessage ack(WorkerMessage message) {
        var kind = switch (message.getKindCase()) {
            case HELLO -> "hello";
            case COMPLETE -> "complete";
            case FAIL -> "fail";
            case HEARTBEAT -> "heartbeat";
            default -> message.getKindCase().name().toLowerCase();
        };
        return EngineMessage.newBuilder().setAck(Ack.newBuilder().setKind(kind).setRequestId(message.getRequestId())).build();
    }

    static EngineMessage error(WorkerMessage message, String kind, String code) {
        return EngineMessage.newBuilder().setError(io.mateu.workflow.worker.grpc.Error.newBuilder().setKind(kind)
                .setCode(code).setMessage("because").setRequestId(message.getRequestId())).build();
    }

    @Override
    public void close() {
        server.shutdownNow();
    }

    private final class Keys implements ServerInterceptor {
        @Override
        public <Q, R> ServerCall.Listener<Q> interceptCall(ServerCall<Q, R> call, Metadata headers, ServerCallHandler<Q, R> next) {
            var key = headers.get(API_KEY);
            keys.add(String.valueOf(key));
            gatewayKeys.add(String.valueOf(headers.get(GATEWAY)));
            if (requiredKey != null && !requiredKey.equals(key)) {
                call.close(Status.UNAUTHENTICATED.withDescription("Missing or invalid x-api-key"), new Metadata());
                return new ServerCall.Listener<>() {
                };
            }
            return next.startCall(call, headers);
        }
    }

    private final class Service extends WorkerStreamGrpc.WorkerStreamImplBase {
        @Override
        public StreamObserver<WorkerMessage> connect(StreamObserver<EngineMessage> out) {
            stream = out;
            return new StreamObserver<>() {
                @Override
                public void onNext(WorkerMessage message) {
                    received.add(message);
                    var answer = responder.apply(message);
                    if (answer != null) {
                        synchronized (out) {
                            out.onNext(answer);
                        }
                    }
                }

                @Override
                public void onError(Throwable t) {
                }

                @Override
                public void onCompleted() {
                    received.add(WorkerMessage.getDefaultInstance());
                    out.onCompleted();
                }
            };
        }
    }
}
