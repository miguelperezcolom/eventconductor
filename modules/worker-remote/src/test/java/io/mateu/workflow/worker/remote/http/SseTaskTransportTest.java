package io.mateu.workflow.worker.remote.http;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.mateu.workflow.dtos.MessageType;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.worker.remote.RemoteTask;
import io.mateu.workflow.worker.remote.RemoteTaskTransport.LeaseStatus;
import io.mateu.workflow.worker.remote.RemoteTaskTransport.ReplyOutcome;
import io.mateu.workflow.worker.remote.RemoteTransportException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The SSE delivery against a stub engine: credentials and headers, buffering, reconnects, refusals. */
class SseTaskTransportTest {

    HttpServer server;
    SseTaskTransport transport;
    final List<HttpExchange> streams = new CopyOnWriteArrayList<>();
    final List<String> replies = new CopyOnWriteArrayList<>();
    /** What the stub does with each stream request: write events, then return (the stream ends) or hold. */
    volatile BiConsumer<HttpExchange, Integer> behaviour;
    final CountDownLatch release = new CountDownLatch(1);

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/workflow/api/workers/stream", exchange -> {
            streams.add(exchange);
            behaviour.accept(exchange, streams.size());
        });
        server.createContext("/workflow/api/workers/tasks", exchange -> {
            try (exchange) {
                replies.add(exchange.getRequestURI().getPath() + " " + new String(exchange.getRequestBody().readAllBytes(),
                        StandardCharsets.UTF_8));
                if (exchange.getRequestURI().getPath().endsWith("/heartbeat")) {
                    var body = "{\"cancelled\":false}".getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                } else {
                    exchange.sendResponseHeaders(204, -1);
                }
            }
        });
        server.start();
        transport = new SseTaskTransport(new HttpLongPollTransport.Config(
                URI.create("http://localhost:" + server.getAddress().getPort() + "/"), null, "secret", null,
                Map.of("X-Gateway-Key", "gw"), "w 1", Duration.ofSeconds(2), Duration.ofSeconds(5)));
    }

    @AfterEach
    void stop() {
        release.countDown();
        transport.close();
        server.stop(0);
    }

    static String task(String id) {
        return "event: task\nid: " + id + "\ndata: {\"id\":\"" + id + "\",\"processId\":\"p-" + id + "\","
                + "\"workflowDefinitionId\":\"wd\",\"stepId\":\"charge\",\"taskId\":\"charge@1\",\"topic\":\"payments\","
                + "\"variables\":{\"amount\":\"42\"},\"attempt\":2,\"delivery\":1,\"leaseToken\":\"lt-" + id + "\","
                + "\"deadline\":\"2099-01-01T00:00:00Z\"}\n\n";
    }

    static void open(HttpExchange exchange) {
        try {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    static void write(HttpExchange exchange, String text) {
        try {
            OutputStream out = exchange.getResponseBody();
            out.write(text.getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Opens, writes {@code events}, then holds the stream until the test ends. */
    BiConsumer<HttpExchange, Integer> holding(String events) {
        return (exchange, n) -> {
            open(exchange);
            write(exchange, "event: open\ndata: {\"streamId\":\"s-" + n + "\",\"keepaliveMs\":15000}\n\n" + events);
            await(release, 30);
            exchange.close();
        };
    }

    static void await(CountDownLatch latch, long seconds) {
        try {
            latch.await(seconds, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private List<RemoteTask> receive(int max) throws Exception {
        return transport.receive(List.of("payments", "refunds"), max, Duration.ofSeconds(45), Duration.ofSeconds(3));
    }

    /** The stub does not end the stream, as an engine that only knows long-polls does not. */
    @Test
    void stoppingGivesBackWhatNobodyReceivedAndHangsUp() throws Exception {
        server.createContext("/workflow/api/workers/deactivate", exchange -> {
            try (exchange) {
                replies.add("deactivate");
                exchange.sendResponseHeaders(200, -1);
            }
        });
        behaviour = holding(task("se-1") + task("se-2"));
        assertThat(receive(1)).hasSize(1);

        transport.deactivate();

        assertThat(replies).hasSize(2);
        assertThat(replies.get(0)).isEqualTo("deactivate");
        assertThat(replies.get(1)).contains("/tasks/se-2/release").contains("lt-se-2");
        assertThat(receive(3)).as("no stream is opened again").isEmpty();
        assertThat(streams).hasSize(1);
    }

    @Test
    void opensTheStreamWithItsCredentialsAndHandsOutThePushedTasks() throws Exception {
        behaviour = holding(task("se-1") + ": comment\n\n" + "event: ping\ndata:\n\n" + task("se-2"));

        var first = receive(1);
        assertThat(first).hasSize(1);
        var task = first.get(0);
        assertThat(task.id()).isEqualTo("se-1");
        assertThat(task.attempt()).isEqualTo(2);
        assertThat(task.leaseToken()).isEqualTo("lt-se-1");
        assertThat(task.variables()).containsExactly(new Variable("amount", "42"));

        var request = streams.get(0);
        assertThat(request.getRequestMethod()).isEqualTo("GET");
        assertThat(request.getRequestHeaders().getFirst("X-Api-Key")).isEqualTo("secret");
        assertThat(request.getRequestHeaders().getFirst("X-Gateway-Key")).isEqualTo("gw");
        assertThat(request.getRequestHeaders().getFirst("Accept")).isEqualTo("text/event-stream");
        assertThat(request.getRequestURI().getRawQuery())
                .isEqualTo("workerId=w%201&topics=payments%2Crefunds&maxTasks=1&leaseMs=45000");

        // The second was buffered: handed out without another request.
        Thread.sleep(200);
        assertThat(receive(1)).extracting(RemoteTask::id).containsExactly("se-2");
        assertThat(transport.connectionsOpened()).isEqualTo(1);
        assertThat(transport.describe()).endsWith("/workflow/api/workers/stream (replies over HTTP)");
    }

    @Test
    void anIdleStreamIsKeptAndAWaitThatRunsOutAnswersEmpty() throws Exception {
        behaviour = holding("");
        assertThat(transport.receive(List.of("payments"), 2, Duration.ofSeconds(30), Duration.ofMillis(300))).isEmpty();
        assertThat(transport.receive(List.of("payments"), 2, Duration.ofSeconds(30), Duration.ofMillis(300))).isEmpty();
        assertThat(transport.connectionsOpened()).isEqualTo(1);
        // Asking for more than the stream was granted reopens it with the larger credit.
        assertThat(transport.receive(List.of("payments"), 4, Duration.ofSeconds(30), Duration.ofMillis(300))).isEmpty();
        assertThat(transport.connectionsOpened()).isEqualTo(2);
        assertThat(streams.get(1).getRequestURI().getRawQuery()).contains("maxTasks=4");
        assertThat(transport.receive(List.of("payments"), 0, Duration.ofSeconds(30), Duration.ofMillis(300))).isEmpty();
    }

    @Test
    void aStreamTheEngineEndsIsReopenedAndOneThatEndsAtOnceBacksOff() throws Exception {
        behaviour = (exchange, n) -> {
            open(exchange);
            if (n == 1) {
                write(exchange, task("se-1"));
                exchange.close(); // ends at once: suspicious
            } else if (n == 2) {
                write(exchange, ": opened\n\n");
                sleep(1_300);
                write(exchange, task("se-2"));
                exchange.close(); // ended after a while: a rotation
            } else {
                write(exchange, task("se-3"));
                await(release, 30);
                exchange.close();
            }
        };

        assertThat(receive(1)).extracting(RemoteTask::id).containsExactly("se-1");
        assertThatThrownBy(() -> receive(1)).isInstanceOf(RemoteTransportException.class)
                .satisfies(e -> assertThat(((RemoteTransportException) e).retryable()).isTrue())
                .hasMessageContaining("right after opening");
        assertThat(receive(1)).extracting(RemoteTask::id).containsExactly("se-2");
        sleep(300);
        // Ended cleanly after a while (a rotation): reopened at once, no failure.
        assertThat(receive(1)).extracting(RemoteTask::id).containsExactly("se-3");
        assertThat(transport.connectionsOpened()).isEqualTo(3);
    }

    @Test
    void aStreamCutMidEventIsDroppedAndTheNextReceiveReconnects() throws Exception {
        behaviour = (exchange, n) -> {
            if (n == 1) {
                open(exchange);
                write(exchange, "event: open\ndata: {}\n\n");
                sleep(1_200);
                // A truncated event, then the stream goes: the half event is dropped.
                write(exchange, "event: task\ndata: {");
                try {
                    exchange.getResponseBody().close();
                } catch (IOException ignored) {
                    // gone
                }
                return;
            }
            holding(task("se-9")).accept(exchange, n);
        };

        var outcome = catchReceive();
        assertThat(transport.receive(List.of("payments"), 1, Duration.ofSeconds(30), Duration.ofSeconds(3)))
                .extracting(RemoteTask::id).containsExactly("se-9");
        assertThat(outcome).isNotNull();
        assertThat(transport.connectionsOpened()).isEqualTo(2);
    }

    /** A receive through a broken stream: either a retryable failure or an empty answer. */
    private String catchReceive() {
        try {
            return "empty:" + transport.receive(List.of("payments"), 1, Duration.ofSeconds(30), Duration.ofSeconds(3));
        } catch (RemoteTransportException e) {
            assertThat(e.retryable()).isTrue();
            return e.getMessage();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void aSilentStreamIsGivenUpAfterThreeKeepalives() throws Exception {
        behaviour = (exchange, n) -> {
            open(exchange);
            // keepaliveMs 1000 → 3s, raised to the 5s floor
            write(exchange, "event: open\ndata: {\"keepaliveMs\":1000}\n\n");
            await(release, 30);
            exchange.close();
        };
        var started = System.nanoTime();
        assertThatThrownBy(() -> transport.receive(List.of("payments"), 1, Duration.ofSeconds(30), Duration.ofSeconds(10)))
                .isInstanceOf(RemoteTransportException.class).hasMessageContaining("keepalives stopped");
        assertThat(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - started)).isBetween(4L, 9L);
    }

    @Test
    void refusalsCarryTheStatusRetryabilityAndAHint() {
        behaviour = (exchange, n) -> {
            try (exchange) {
                var body = "{\"detail\":\"no\"}".getBytes(StandardCharsets.UTF_8);
                if (n == 1) {
                    exchange.sendResponseHeaders(401, body.length);
                } else if (n == 2) {
                    exchange.getResponseHeaders().add("Retry-After", "2");
                    exchange.sendResponseHeaders(429, body.length);
                } else {
                    exchange.sendResponseHeaders(404, body.length);
                }
                exchange.getResponseBody().write(body);
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        };

        assertThatThrownBy(() -> receive(1)).isInstanceOf(RemoteTransportException.class)
                .hasMessageContaining("HTTP 401").hasMessageContaining("api-key")
                .satisfies(e -> assertThat(((RemoteTransportException) e).retryable()).isFalse());
        assertThatThrownBy(() -> receive(1)).isInstanceOf(RemoteTransportException.class)
                .satisfies(e -> {
                    var refused = (RemoteTransportException) e;
                    assertThat(refused.retryable()).isTrue();
                    assertThat(refused.retryAfter()).isEqualTo(Duration.ofSeconds(2));
                    assertThat(refused.status()).isEqualTo(429);
                });
        assertThatThrownBy(() -> receive(1)).hasMessageContaining("delivery=polling");
    }

    @Test
    void anUnreachableEngineIsRetryable() {
        server.stop(0);
        assertThatThrownBy(() -> receive(1)).isInstanceOf(RemoteTransportException.class)
                .satisfies(e -> assertThat(((RemoteTransportException) e).retryable()).isTrue());
    }

    @Test
    void repliesGoOverTheHttpEndpoints() throws Exception {
        behaviour = holding(task("se-1"));
        transport.start(id -> { });
        var task = receive(1).get(0);

        assertThat(transport.complete(task, List.of(new Variable("ok", "yes")))).isEqualTo(ReplyOutcome.ACCEPTED);
        assertThat(transport.fail(task, "BOOM: no")).isEqualTo(ReplyOutcome.ACCEPTED);
        assertThat(transport.extend(task, Duration.ofSeconds(30))).isEqualTo(LeaseStatus.ACTIVE);
        assertThat(replies).hasSize(3);
        assertThat(replies.get(0)).startsWith("/workflow/api/workers/tasks/se-1/complete").contains("\"attempt\":2");
        assertThat(replies.get(2)).contains("lt-se-1");
    }

    @Test
    void reportsDuringATaskGoOverTheHttpEndpointsToo() throws Exception {
        behaviour = holding(task("se-1"));
        transport.start(id -> { });
        var task = receive(1).get(0);

        assertThat(transport.log(task, MessageType.Warning, "slow gateway")).isEqualTo(ReplyOutcome.ACCEPTED);
        assertThat(transport.resource(task, "Invoice", "https://example.com/i/1")).isEqualTo(ReplyOutcome.ACCEPTED);
        assertThat(transport.variables(task, List.of(new Variable("progress", "50")))).isEqualTo(ReplyOutcome.ACCEPTED);
        assertThat(replies).hasSize(3);
        assertThat(replies.get(0)).startsWith("/workflow/api/workers/tasks/se-1/log").contains("slow gateway");
        assertThat(replies.get(1)).startsWith("/workflow/api/workers/tasks/se-1/resources").contains("https://example.com/i/1");
        assertThat(replies.get(2)).startsWith("/workflow/api/workers/tasks/se-1/variables").contains("progress");
    }

    /** Stopped and started again, as a context's lifecycle does: it receives as the first time. */
    @Test
    void aTransportStartedAgainReceivesAgain() throws Exception {
        behaviour = (exchange, n) -> {
            open(exchange);
            write(exchange, task("again-" + n));
            hold();
        };
        transport.start(taskId -> { });
        assertThat(transport.receive(List.of("payments"), 1, Duration.ofSeconds(30), Duration.ofSeconds(5)))
                .extracting(RemoteTask::id).containsExactly("again-1");
        try {
            transport.deactivate();
        } catch (RemoteTransportException noSuchPathInTheStub) {
            // the stub's 404
        }
        transport.close();

        transport.start(taskId -> { });
        assertThat(transport.receive(List.of("payments"), 1, Duration.ofSeconds(30), Duration.ofSeconds(5)))
                .extracting(RemoteTask::id).containsExactly("again-2");
    }

    /** One limit for the whole stop, and not one for each task that was pushed and not started. */
    @Test
    void anEngineThatDoesNotAnswerHoldsUpTheStopOnce() throws Exception {
        server.createContext("/workflow/api/workers/deactivate", exchange -> hold());
        behaviour = (exchange, n) -> {
            open(exchange);
            write(exchange, task("b-1") + task("b-2") + task("b-3") + task("b-4"));
            hold();
        };
        assertThat(transport.receive(List.of("payments"), 1, Duration.ofSeconds(30), Duration.ofSeconds(5))).hasSize(1);

        var started = System.nanoTime();
        assertThatThrownBy(() -> transport.deactivate()).isInstanceOf(RemoteTransportException.class);

        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(9));
        assertThat(replies).as("not given back one by one").isEmpty();
    }

    private void hold() {
        try {
            release.await(60, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    void afterCloseNothingIsReceived() throws Exception {
        behaviour = holding(task("se-1") + task("se-2"));
        assertThat(receive(1)).hasSize(1);
        Thread.sleep(200);
        transport.close();
        assertThatThrownBy(() -> receive(1)).isInstanceOf(RemoteTransportException.class)
                .hasMessageContaining("closed");
    }

    static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** A refusal whose text never ends (a proxy that stalls) is still a refusal, and the worker goes on. */
    @Test
    void aRefusalThatStallsHalfwayIsReported() {
        behaviour = (exchange, n) -> {
            try {
                exchange.sendResponseHeaders(503, 40);
                write(exchange, "{");
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
            await(release, 30);
            exchange.close();
        };
        org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(Duration.ofSeconds(15), () ->
                assertThatThrownBy(() -> receive(1)).isInstanceOfSatisfying(RemoteTransportException.class, e -> {
                    assertThat(e.status()).isEqualTo(503);
                    assertThat(e.retryable()).isTrue();
                }));
    }
}
