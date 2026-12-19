package io.mateu.workflow.e2e;

import com.sun.net.httpserver.HttpServer;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.e2e.support.E2eConfig;
import io.mateu.workflow.e2e.support.E2eTestApplication;
import io.mateu.workflow.e2e.support.TestWorker;
import io.mateu.workflow.worker.api.TaskFailure;
import io.mateu.workflow.worker.api.TaskHandler;
import io.mateu.workflow.worker.api.TaskRegistration;
import io.mateu.workflow.worker.api.WorkerApiAutoConfiguration;
import io.mateu.workflow.worker.remote.RemoteWorkerLifecycle;
import io.mateu.workflow.worker.remote.WorkerRemoteAutoConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * worker-remote against a real engine: the engine (embedded, memory) serves topic {@code http-payments} over
 * HTTP, and a <b>separate Spring context</b> — only worker-api and worker-remote's autoconfiguration, as a
 * remote worker application has — serves its {@code charge} step with an ordinary {@link TaskHandler}. The
 * next step ({@code ship}) is served by the embedded test worker, so a process that completes went through
 * both.
 */
@SpringBootTest(classes = E2eTestApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.main.web-application-type=servlet",
                "spring.autoconfigure.exclude=",
                "workflow.workers.http.enabled=true",
                "workflow.workers.http.topics=http-payments",
                "workflow.workers.http.api-keys.remote=remote-key",
        })
@Import(E2eConfig.class)
class RemoteWorkerE2eTest extends AbstractE2eTest {

    public record ChargeIn(String amount) {
    }

    public record ChargeOut(String chargeId, int cents) {
    }

    /** The remote worker application: the task registration and nothing of the engine. */
    @ImportAutoConfiguration({WorkerApiAutoConfiguration.class, WorkerRemoteAutoConfiguration.class})
    static class RemoteWorkerApplication {
        static volatile Function<ChargeIn, ChargeOut> behaviour;

        @Bean
        TaskRegistration<ChargeIn, ChargeOut> charge() {
            return new TaskRegistration<>("charge", 1, "http-payments", ChargeIn.class, ChargeOut.class,
                    (TaskHandler<ChargeIn, ChargeOut>) (input, context) -> behaviour.apply(input));
        }
    }

    @LocalServerPort int port;
    @org.springframework.beans.factory.annotation.Autowired
    org.springframework.context.ApplicationContext engineContext;

    private final List<AutoCloseable> closing = new ArrayList<>();

    @AfterEach
    void close() throws Exception {
        for (var closeable : closing.reversed()) {
            closeable.close();
        }
    }

    private ConfigurableApplicationContext remoteWorker(String url, String... more) {
        var context = new SpringApplicationBuilder(RemoteWorkerApplication.class)
                .web(WebApplicationType.NONE)
                .properties(
                        "spring.config.name=remote-worker-e2e",   // not the engine's application.properties
                        "eventconductor.worker.remote.url=" + url,
                        "eventconductor.worker.remote.api-key=remote-key",
                        "eventconductor.worker.remote.wait=2s",
                        "eventconductor.worker.remote.lease=10s",
                        "eventconductor.worker.remote.backoff-initial=100ms",
                        "eventconductor.worker.remote.backoff-max=500ms",
                        "eventconductor.worker.remote.shutdown-grace=2s")
                .properties(more)
                .run();
        closing.add(context);
        return context;
    }

    @Test
    void aRemoteWorkerServesTheStepAndTheProcessCompletes() {
        worker.on("ship", TestWorker.succeed());
        RemoteWorkerApplication.behaviour = input -> new ChargeOut("ch-" + input.amount(), Integer.parseInt(input.amount()) * 100);
        var context = remoteWorker("http://localhost:" + port);
        assertThat(context.getBean(RemoteWorkerLifecycle.class).worker().settings().topics())
                .containsExactly("http-payments");

        createProcess("http-worker", "rw-1", new Variable("amount", "42"));

        await().atMost(Duration.ofSeconds(15)).until(() -> process("rw-1").getStatus() == ProcessStatus.COMPLETED);
        var shipped = worker.received().stream().filter(r -> r.stepId().equals("ship")).findFirst().orElseThrow();
        assertThat(shipped.variables()).contains(new Variable("chargeId", "ch-42"), new Variable("cents", "4200"));
        assertThat(worker.invocationsOf("charge")).as("the embedded worker never saw the remote step").isZero();
    }

    /**
     * A worker that stops while the engine holds its long-poll: before 2.51 the next task was leased to that dead
     * request and waited for the lease (here 60 s) to expire. Now the worker ends the poll as it stops, and the
     * worker that comes next gets the task at once.
     */
    @Test
    void aTaskQueuedAfterAWorkerStoppedGoesToTheNextWorkerNotToTheStoppedOnesLongPoll() {
        worker.on("ship", TestWorker.succeed());
        RemoteWorkerApplication.behaviour = input -> new ChargeOut("ch-" + input.amount(), 1);
        var long_ = new String[]{"eventconductor.worker.remote.wait=20s", "eventconductor.worker.remote.lease=60s"};
        var first = remoteWorker("http://localhost:" + port, long_);
        var waiters = engineContext.getBean(io.mateu.workflow.application.httpworkers.HttpTaskWaiters.class);
        await().atMost(Duration.ofSeconds(5)).until(() -> waiters.waitingCount() == 1);
        first.close();
        await("its long-poll ended on the engine").atMost(Duration.ofSeconds(1)).until(() -> waiters.waitingCount() == 0);

        remoteWorker("http://localhost:" + port, long_);
        await().atMost(Duration.ofSeconds(5)).until(() -> waiters.waitingCount() == 1);
        createProcess("http-worker", "rw-stop", new Variable("amount", "3"));

        await().atMost(Duration.ofSeconds(10)).until(() -> process("rw-stop").getStatus() == ProcessStatus.COMPLETED);
    }

    @Test
    void aHandlerExceptionSpendsTheStepsRetriesAndTheRetrySucceeds() {
        worker.on("ship", TestWorker.succeed());
        var calls = new AtomicInteger();
        RemoteWorkerApplication.behaviour = input -> {
            if (calls.incrementAndGet() == 1) {
                throw new IllegalStateException("payment gateway timed out");
            }
            return new ChargeOut("ch-retry", 1);
        };
        remoteWorker("http://localhost:" + port);

        createProcess("http-worker", "rw-2", new Variable("amount", "1"));

        await().atMost(Duration.ofSeconds(15)).until(() -> process("rw-2").getStatus() == ProcessStatus.COMPLETED);
        assertThat(calls.get()).isEqualTo(2);
        assertThat(errorsOf("rw-2")).anySatisfy(error -> assertThat(error).contains("payment gateway timed out"));
    }

    @Test
    void aNonRetryableTaskFailureFailsTheStepAtOnce() {
        var calls = new AtomicInteger();
        RemoteWorkerApplication.behaviour = input -> {
            calls.incrementAndGet();
            throw new TaskFailure("CARD_INVALID", "the card number is wrong", false);
        };
        remoteWorker("http://localhost:" + port);

        createProcess("http-worker", "rw-3", new Variable("amount", "5"));

        await().atMost(Duration.ofSeconds(15)).until(() -> process("rw-3").getStatus() == ProcessStatus.ERROR);
        assertThat(calls.get()).as("retries: 1 not spent on a final failure").isEqualTo(1);
        assertThat(errorsOf("rw-3")).anySatisfy(error -> assertThat(error).contains("CARD_INVALID: the card number is wrong"));
    }

    /**
     * An output over the engine's input limits used to be answered "retry" (503); the worker gave up, the lease
     * expired, and the handler — with its side effects — ran again at every lease expiry, for ever. The step
     * fails, once, with the reason.
     */
    @Test
    void aHandlerOutputOverTheEnginesInputLimitsFailsTheStepInsteadOfRunningAgain() {
        var calls = new AtomicInteger();
        RemoteWorkerApplication.behaviour = input -> {
            calls.incrementAndGet();
            return new ChargeOut("x".repeat(1_100_000), 1);
        };
        remoteWorker("http://localhost:" + port, "eventconductor.worker.remote.lease=2s",
                "eventconductor.worker.remote.reply-attempts=3");

        createProcess("http-worker", "rw-oversized", new Variable("amount", "1"));

        await().atMost(Duration.ofSeconds(15)).until(() -> process("rw-oversized").getStatus() == ProcessStatus.ERROR);
        assertThat(errorsOf("rw-oversized")).anySatisfy(error -> assertThat(error)
                .contains("WORKER_REPLY_REJECTED").contains("variable 'chargeId'").contains("1100000 characters"));
        // Past the lease: nothing is left in the queue to deliver again, and retries: 1 was not spent on it.
        await().pollDelay(Duration.ofSeconds(3)).atMost(Duration.ofSeconds(5)).until(() -> true);
        assertThat(calls.get()).as("the handler ran once").isEqualTo(1);
        assertThat(logsOf("rw-oversized")).noneMatch(line -> line.contains("redelivered"));
    }

    /**
     * An Error is not an Exception: it was never reported, so the task came back at every lease expiry. It fails
     * the step like any other failure of the handler — spending the step's retries (retries: 1 → two runs).
     */
    @Test
    void aHandlerThatThrowsAnErrorFailsTheStepInsteadOfRunningAgainForEver() {
        var calls = new AtomicInteger();
        RemoteWorkerApplication.behaviour = input -> {
            calls.incrementAndGet();
            throw new NoClassDefFoundError("com/acme/Missing");
        };
        remoteWorker("http://localhost:" + port, "eventconductor.worker.remote.lease=2s");

        createProcess("http-worker", "rw-error", new Variable("amount", "1"));

        await().atMost(Duration.ofSeconds(15)).until(() -> process("rw-error").getStatus() == ProcessStatus.ERROR);
        assertThat(errorsOf("rw-error")).anySatisfy(error -> assertThat(error)
                .contains("java.lang.NoClassDefFoundError: com/acme/Missing"));
        await().pollDelay(Duration.ofSeconds(3)).atMost(Duration.ofSeconds(5)).until(() -> true);
        assertThat(calls.get()).as("the first run and the step's one retry").isEqualTo(2);
        assertThat(logsOf("rw-error")).noneMatch(line -> line.contains("redelivered"));
    }

    @Test
    void aWorkerStartedWhileTheEngineIsUnreachableServesItOnceItIsUp() throws Exception {
        worker.on("ship", TestWorker.succeed());
        RemoteWorkerApplication.behaviour = input -> new ChargeOut("ch-late", 7);
        var gatewayPort = freePort();
        var context = remoteWorker("http://localhost:" + gatewayPort);
        var remote = context.getBean(RemoteWorkerLifecycle.class).worker();
        createProcess("http-worker", "rw-4", new Variable("amount", "7"));

        await().atMost(Duration.ofSeconds(10)).until(remote::engineUnavailable);
        assertThat(process("rw-4").getStatus()).isEqualTo(ProcessStatus.RUNNING);

        closing.add(forwarder(gatewayPort, port));

        await().atMost(Duration.ofSeconds(20)).until(() -> process("rw-4").getStatus() == ProcessStatus.COMPLETED);
        assertThat(remote.engineUnavailable()).isFalse();
    }

    private static int freePort() throws Exception {
        try (var socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    /** A plain HTTP forwarder to the engine, started late: the network path to the engine "coming up". */
    private static AutoCloseable forwarder(int listen, int engine) throws Exception {
        var client = HttpClient.newHttpClient();
        var server = HttpServer.create(new InetSocketAddress("localhost", listen), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/", exchange -> {
            try (exchange) {
                var request = HttpRequest.newBuilder(URI.create("http://localhost:" + engine + exchange.getRequestURI()))
                        .method(exchange.getRequestMethod(),
                                HttpRequest.BodyPublishers.ofByteArray(exchange.getRequestBody().readAllBytes()));
                for (var header : List.of("X-Api-Key", "Content-Type", "Accept")) {
                    var value = exchange.getRequestHeaders().getFirst(header);
                    if (value != null) {
                        request.header(header, value);
                    }
                }
                var response = client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
                response.headers().firstValue("Content-Type")
                        .ifPresent(type -> exchange.getResponseHeaders().add("Content-Type", type));
                var body = response.body();
                exchange.sendResponseHeaders(response.statusCode(), body.length == 0 ? -1 : body.length);
                if (body.length > 0) {
                    exchange.getResponseBody().write(body);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
        return () -> server.stop(0);
    }
}
