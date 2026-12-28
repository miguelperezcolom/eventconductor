package io.mateu.workflow.e2e;

import io.mateu.workflow.application.httpworkers.HttpTask;
import io.mateu.workflow.application.httpworkers.HttpTaskService;
import io.mateu.workflow.application.httpworkers.HttpTaskSignal;
import io.mateu.workflow.application.httpworkers.HttpTaskWaiters;
import io.mateu.workflow.application.httpworkers.HttpWorkerMetrics;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.grpcworkers.GrpcWorkerAuthInterceptor;
import io.mateu.workflow.grpcworkers.GrpcWorkersProperties;
import io.mateu.workflow.grpcworkers.GrpcWorkersServer;
import io.mateu.workflow.grpcworkers.WorkerStreamService;
import io.mateu.workflow.infra.config.HttpWorkersProperties;
import io.mateu.workflow.infra.config.MessageApiProperties;
import io.mateu.workflow.infra.out.memory.InMemoryHttpTaskQueue;
import io.mateu.workflow.worker.api.TaskDispatcher;
import io.mateu.workflow.worker.api.TaskHandler;
import io.mateu.workflow.worker.api.TaskRegistration;
import io.mateu.workflow.worker.api.TaskRegistry;
import io.mateu.workflow.worker.api.TaskTracing;
import io.mateu.workflow.worker.remote.RemoteWorker;
import io.mateu.workflow.worker.remote.grpc.GrpcStreamTransport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.Closeable;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * A worker that leaves, over the real gRPC door and the real remote worker: one that stops in order, and one whose
 * network goes silent without its connection closing. The tasks go to the worker that stays.
 */
@Timeout(180)
class GrpcWorkerThatLeavesTest {

    private static final Duration LONG_LEASE = Duration.ofSeconds(60);

    private final InMemoryHttpTaskQueue queue = new InMemoryHttpTaskQueue();
    private final HttpTaskSignal signal = new HttpTaskSignal();
    private final HttpWorkersProperties http = new HttpWorkersProperties();
    private final GrpcWorkersProperties grpc = new GrpcWorkersProperties();
    private final List<RemoteWorker> workers = new ArrayList<>();
    /** Task id to the worker that ran it. */
    private final Map<String, String> ran = new ConcurrentHashMap<>();
    private final CountDownLatch longTask = new CountDownLatch(1);
    private HttpTaskService service;
    private HttpTaskWaiters waiters;
    private WorkerStreamService streams;
    private GrpcWorkersServer server;

    @BeforeEach
    void start() {
        http.setEnabled(true);
        http.setTopics(List.of("t"));
        http.getApiKeys().put("w", "k");
        http.setPollInterval(Duration.ofMillis(100));
        http.setMaxWait(Duration.ofSeconds(2));
        grpc.setEnabled(true);
        grpc.setPort(0);
        grpc.setKeepAliveTime(Duration.ofSeconds(2));
        grpc.setKeepAliveTimeout(Duration.ofSeconds(2));
        service = new HttpTaskService(queue, e -> { }, HttpWorkerMetrics.none(), Clock.systemUTC());
        waiters = new HttpTaskWaiters(service, signal, HttpWorkerMetrics.none(), new HttpTaskWaiters.Settings(200, Duration.ofMillis(100)));
        waiters.start();
        streams = new WorkerStreamService(service, waiters, http, 10, Duration.ofSeconds(4));
        server = new GrpcWorkersServer(grpc, streams, new GrpcWorkerAuthInterceptor(http, new MessageApiProperties()));
        server.start();
    }

    @AfterEach
    void stop() {
        longTask.countDown();
        workers.forEach(RemoteWorker::stop);
        server.stop();
        waiters.stop();
        service.close();
    }

    private void enqueue(String id) {
        queue.offer(HttpTask.queued(id, "p-" + id, "wf", "s", "s", "t", List.of(new Variable("a", "1")), 1,
                LocalDateTime.now(Clock.systemUTC())));
        signal.raise();
    }

    /** Runs a task at once, or, if its id begins with "long", when the test says. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private RemoteWorker worker(String name, int port, int concurrency, Duration lease) {
        var transport = new GrpcStreamTransport(new GrpcStreamTransport.Config("localhost:" + port, false, "k", Map.of(),
                name, concurrency, Duration.ofSeconds(5), Duration.ofSeconds(5)));
        TaskHandler<Map<String, Object>, Map<String, Object>> handler = (input, context) -> {
            if (context.taskExecutionId().startsWith("long")) {
                longTask.await(60, TimeUnit.SECONDS);
            }
            ran.put(context.taskExecutionId(), name);
            return Map.of();
        };
        var registry = new TaskRegistry((List) List.of(new TaskRegistration("s", 1, "t", Map.class, Map.class, handler)));
        var worker = new RemoteWorker(transport, new RemoteWorker.Settings(name, List.of("t"), concurrency, Duration.ofSeconds(1),
                lease, null, Duration.ofMillis(100), Duration.ofMillis(500), 3, Duration.ofSeconds(60)),
                (sink, cancellations) -> new TaskDispatcher(registry, sink, cancellations, true, TaskTracing.NOOP));
        workers.add(worker);
        worker.start();
        return worker;
    }

    private void stoppingWhileItRuns(int concurrency) throws Exception {
        var old = worker("old", server.port(), concurrency, LONG_LEASE);
        await().atMost(Duration.ofSeconds(20)).until(() -> streams.streams() == 1);
        enqueue("long-1");
        await().atMost(Duration.ofSeconds(20)).until(() -> old.inFlight() == 1);

        var stopped = CompletableFuture.runAsync(old::stop);
        await().atMost(Duration.ofSeconds(20)).until(() -> !old.isRunning());
        TimeUnit.MILLISECONDS.sleep(500);
        for (int i = 0; i < 6; i++) {
            enqueue("next-" + i);
        }
        longTask.countDown();
        stopped.get(60, TimeUnit.SECONDS);
        worker("new", server.port(), 1, LONG_LEASE);

        await().atMost(Duration.ofSeconds(20)).until(() -> ran.size() == 7); // a third of the lease
        assertThat(ran).containsEntry("long-1", "old");
        assertThat(ran.entrySet()).filteredOn(e -> e.getKey().startsWith("next")).extracting(Map.Entry::getValue).containsOnly("new");
    }

    @Test
    void theOneWithRoomForMoreIsGivenNoMoreOnceItIsStopping() throws Exception {
        stoppingWhileItRuns(2);
    }

    @Test
    void theOneWithNoRoomIsGivenNoMoreWhenItsTaskEnds() throws Exception {
        stoppingWhileItRuns(1);
    }

    @Test
    void theOneWhoseNetworkGoesSilentIsNoticed() throws Exception {
        try (var hop = new Hop(server.port())) {
            worker("lost", hop.port(), 4, Duration.ofSeconds(2));
            await().atMost(Duration.ofSeconds(20)).until(() -> streams.streams() == 1);
            worker("alive", server.port(), 4, Duration.ofSeconds(2));
            await().atMost(Duration.ofSeconds(20)).until(() -> streams.streams() == 2);

            hop.silent = true;
            await().atMost(Duration.ofSeconds(30)).until(() -> streams.streams() == 1);

            for (int i = 0; i < 20; i++) {
                enqueue("after-" + i);
            }
            await().atMost(Duration.ofSeconds(20)).until(() -> ran.size() == 20);
            assertThat(ran).allSatisfy((task, by) -> assertThat(by).isEqualTo("alive"));
        }
    }

    /** A connection on its way to {@code to} that can go silent both ways without closing. */
    private static final class Hop implements Closeable {
        private final ServerSocket in = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        private final List<Socket> sockets = new CopyOnWriteArrayList<>();
        volatile boolean silent;

        Hop(int to) throws IOException {
            Thread.ofPlatform().daemon().start(() -> {
                try {
                    while (true) {
                        var worker = in.accept();
                        if (silent) {
                            sockets.add(worker);
                            continue; // accepted, and nothing more
                        }
                        var engine = new Socket("localhost", to);
                        sockets.add(worker);
                        sockets.add(engine);
                        pump(worker, engine);
                        pump(engine, worker);
                    }
                } catch (IOException closed) {
                    // the end of the test
                }
            });
        }

        int port() {
            return in.getLocalPort();
        }

        private void pump(Socket from, Socket to) {
            Thread.ofPlatform().daemon().start(() -> {
                try {
                    var buffer = new byte[8192];
                    int read;
                    while ((read = from.getInputStream().read(buffer)) > 0) {
                        if (!silent) {
                            to.getOutputStream().write(buffer, 0, read);
                            to.getOutputStream().flush();
                        }
                    }
                } catch (IOException closed) {
                    // the end of the test
                }
            });
        }

        @Override
        public void close() throws IOException {
            in.close();
            for (var socket : sockets) {
                socket.close();
            }
        }
    }
}
