package io.mateu.workflow.worker.remote;

import com.sun.net.httpserver.HttpServer;
import io.mateu.workflow.worker.api.*;
import io.mateu.workflow.worker.remote.http.HttpLongPollTransport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.*;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** The engine behind a proxy whose connection stalls once, before the answer or in the middle of it. request-timeout 1 s. */
class StalledAnswerTest {

    public record In(String name) { }
    public record Out(String greeting) { }

    final FakeEngine engine = new FakeEngine().start();
    final AtomicReference<String> stall = new AtomicReference<>();
    volatile boolean headersFirst;
    volatile String stalledTask;
    final Map<String, List<Long>> beats = new ConcurrentHashMap<>();
    HttpServer proxy;
    RemoteWorker worker;

    @BeforeEach
    void start() throws Exception {
        var client = HttpClient.newHttpClient();
        proxy = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        proxy.setExecutor(Executors.newCachedThreadPool(r -> { var t = new Thread(r); t.setDaemon(true); return t; }));
        proxy.createContext("/", exchange -> {
            var path = exchange.getRequestURI().getPath();
            var endpoint = path.substring(path.lastIndexOf('/') + 1);
            var body = exchange.getRequestBody().readAllBytes();
            String want = stall.get();
            if (endpoint.equals(want) && stall.compareAndSet(want, null)) {
                stalledTask = path;
                try {
                    if (headersFirst) {
                        exchange.sendResponseHeaders(200, 40);
                        exchange.getResponseBody().write('{');
                        exchange.getResponseBody().flush();
                    }
                    Thread.sleep(60_000);
                } catch (Exception e) { }
                return;
            }
            if (endpoint.equals("heartbeat")) beats.computeIfAbsent(path, k -> new CopyOnWriteArrayList<>()).add(System.currentTimeMillis());
            try {
                var r = client.send(HttpRequest.newBuilder(URI.create(engine.url() + path)).POST(HttpRequest.BodyPublishers.ofByteArray(body)).build(),
                        HttpResponse.BodyHandlers.ofByteArray());
                exchange.sendResponseHeaders(r.statusCode(), r.body().length == 0 ? -1 : r.body().length);
                if (r.body().length > 0) exchange.getResponseBody().write(r.body());
            } catch (InterruptedException e) { }
            exchange.close();
        });
        proxy.start();
    }

    @AfterEach
    void stop() {
        Thread.ofVirtual().start(worker::stop);
        proxy.stop(0);
        engine.close();
    }

    void worker(long taskMillis) {
        var transport = new HttpLongPollTransport(new HttpLongPollTransport.Config(URI.create("http://127.0.0.1:" + proxy.getAddress().getPort()),
                null, "key", null, Map.of(), "w", Duration.ofSeconds(1), Duration.ofSeconds(1)));
        var registry = new TaskRegistry(List.of(new TaskRegistration<>("step", 1, "greetings", In.class, Out.class,
                (TaskHandler<In, Out>) (in, context) -> { Thread.sleep(taskMillis); return new Out("hi"); })));
        worker = new RemoteWorker(transport, new RemoteWorker.Settings("w", List.of("greetings"), 2, Duration.ofMillis(500),
                Duration.ofSeconds(3), Duration.ofMillis(500), Duration.ofMillis(50), Duration.ofMillis(200), 5, Duration.ofSeconds(1)),
                (sink, cancellations) -> new TaskDispatcher(registry, sink, cancellations, true, TaskTracing.NOOP));
        worker.start();
    }

    /** The longest the other task went without a heartbeat while it ran, its lease being 3 s. */
    private long longestGapOfTheOtherTask() throws Exception {
        worker(9_000);
        engine.enqueue("greetings", Map.of("name", "a"));
        engine.enqueue("greetings", Map.of("name", "b"));
        await().atMost(Duration.ofSeconds(5)).until(() -> beats.size() == 2);
        stall.set("heartbeat");
        await().atMost(Duration.ofSeconds(5)).until(() -> stalledTask != null);
        var end = System.currentTimeMillis() + 6_000;
        while (System.currentTimeMillis() < end) Thread.sleep(50);
        var other = beats.entrySet().stream().filter(e -> !e.getKey().equals(stalledTask)).findFirst().orElseThrow().getValue();
        var times = new ArrayList<>(other);
        times.add(end);
        long gap = 0;
        for (int i = 1; i < times.size(); i++) gap = Math.max(gap, times.get(i) - times.get(i - 1));
        return gap;
    }

    @Test
    void aHeartbeatWithoutAnswerTimesOutAndTheOtherTaskKeepsItsLease() throws Exception {
        assertThat(longestGapOfTheOtherTask()).isLessThan(3_000);
    }

    @Test
    void aHeartbeatWhoseAnswerStallsHalfwayDoesNotCostTheOtherTaskItsLease() throws Exception {
        headersFirst = true;
        assertThat(longestGapOfTheOtherTask()).isLessThan(3_000);
    }

    private boolean servesAfterAStalledActivation() {
        stall.set("activate");
        worker(10);
        await().atMost(Duration.ofSeconds(5)).until(() -> stalledTask != null);
        var task = engine.enqueue("greetings", Map.of("name", "a"));
        try {
            await().atMost(Duration.ofSeconds(20)).until(() -> engine.completed.containsKey(task.id));
            return true;
        } catch (org.awaitility.core.ConditionTimeoutException e) {
            return false;
        }
    }

    @Test
    void anActivationWithoutAnswerIsGivenUp() {
        assertThat(servesAfterAStalledActivation()).isTrue();
    }

    @Test
    void anActivationWhoseAnswerStallsHalfwayIsGivenUp() {
        headersFirst = true;
        assertThat(servesAfterAStalledActivation()).isTrue();
    }
}
