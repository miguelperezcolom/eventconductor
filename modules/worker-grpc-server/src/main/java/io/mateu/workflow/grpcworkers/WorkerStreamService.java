package io.mateu.workflow.grpcworkers;

import io.grpc.Status;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.StreamObserver;
import io.mateu.workflow.application.httpworkers.HttpTaskService;
import io.mateu.workflow.application.httpworkers.HttpTaskWaiters;
import io.mateu.workflow.infra.config.HttpWorkersProperties;
import io.mateu.workflow.worker.grpc.EngineMessage;
import io.mateu.workflow.worker.grpc.WorkerMessage;
import io.mateu.workflow.worker.grpc.WorkerStreamGrpc;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * The {@code WorkerStream} service: one {@link WorkerSession} per open stream, at most {@code max-streams}
 * on this node, and a ticker that lets every session notice leases that ran out.
 */
public class WorkerStreamService extends WorkerStreamGrpc.WorkerStreamImplBase {

    private static final Logger log = LoggerFactory.getLogger(WorkerStreamService.class);

    private final HttpTaskService service;
    private final HttpTaskWaiters waiters;
    private final HttpWorkersProperties properties;
    private final int maxStreams;
    private final Duration silence;

    private final Set<WorkerSession> sessions = ConcurrentHashMap.newKeySet();
    private final ScheduledExecutorService ticker;
    private volatile boolean stopping;

    public WorkerStreamService(HttpTaskService service, HttpTaskWaiters waiters, HttpWorkersProperties properties,
                               int maxStreams) {
        this(service, waiters, properties, maxStreams, Duration.ZERO);
    }

    /** @param silence how long a worker whose lease ran out in silence is given nothing: see {@link WorkerSession} */
    public WorkerStreamService(HttpTaskService service, HttpTaskWaiters waiters, HttpWorkersProperties properties,
                               int maxStreams, Duration silence) {
        this.silence = silence;
        this.service = service;
        this.waiters = waiters;
        this.properties = properties;
        this.maxStreams = Math.max(1, maxStreams);
        this.ticker = Executors.newSingleThreadScheduledExecutor(runnable -> {
            var thread = new Thread(runnable, "grpc-workers-tick");
            thread.setDaemon(true);
            return thread;
        });
        ticker.scheduleWithFixedDelay(this::tick, 1, 1, TimeUnit.SECONDS);
    }

    @Override
    public StreamObserver<WorkerMessage> connect(StreamObserver<EngineMessage> responseObserver) {
        var out = (ServerCallStreamObserver<EngineMessage>) responseObserver;
        if (stopping) {
            return refuse(out, Status.UNAVAILABLE.withDescription("The engine is shutting down; reconnect to another node"));
        }
        var credential = GrpcWorkerAuthInterceptor.CREDENTIAL.get();
        WorkerSession session;
        synchronized (sessions) {
            if (sessions.size() >= maxStreams) {
                log.warn("A worker stream was refused: {} are open on this node (workflow.workers.grpc.max-streams)",
                        sessions.size());
                return refuse(out, Status.RESOURCE_EXHAUSTED.withDescription("Too many worker streams on this node ("
                        + maxStreams + "); retry shortly"));
            }
            session = new WorkerSession(out, service, waiters, properties,
                    credential == null ? "unknown" : credential, silence, sessions::remove);
            sessions.add(session);
        }
        return session;
    }

    /** Open streams on this node. */
    public int streams() {
        return sessions.size();
    }

    /** Ends every stream (workers reconnect, to this node once it is back or to another) and stops the ticker. */
    public void shutdown() {
        stopping = true;
        ticker.shutdownNow();
        for (var session : List.copyOf(sessions)) {
            session.close(Status.UNAVAILABLE.withDescription("The engine is shutting down; reconnect"));
        }
    }

    private void tick() {
        for (var session : sessions) {
            try {
                session.tick();
            } catch (RuntimeException e) {
                log.warn("gRPC worker session tick failed", e);
            }
        }
    }

    private static StreamObserver<WorkerMessage> refuse(ServerCallStreamObserver<EngineMessage> out, Status status) {
        out.onError(status.asRuntimeException());
        return new StreamObserver<>() {
            @Override
            public void onNext(WorkerMessage value) {
            }

            @Override
            public void onError(Throwable t) {
            }

            @Override
            public void onCompleted() {
            }
        };
    }
}
