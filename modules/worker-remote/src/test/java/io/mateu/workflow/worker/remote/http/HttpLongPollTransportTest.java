package io.mateu.workflow.worker.remote.http;

import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.worker.FailureMarkers;
import io.mateu.workflow.worker.remote.FakeEngine;
import io.mateu.workflow.worker.remote.FakeEngine.Answer;
import io.mateu.workflow.worker.remote.RemoteTask;
import io.mateu.workflow.worker.remote.RemoteTaskTransport.LeaseStatus;
import io.mateu.workflow.worker.remote.RemoteTaskTransport.ReplyOutcome;
import io.mateu.workflow.worker.remote.RemoteTransportException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HttpLongPollTransportTest {

    FakeEngine engine;
    HttpLongPollTransport transport;

    @BeforeEach
    void start() {
        engine = new FakeEngine().start();
        transport = transport(engine.url(), "secret", null, Map.of("X-Gateway-Key", "gw"));
    }

    @AfterEach
    void stop() {
        engine.close();
    }

    static HttpLongPollTransport transport(String url, String key, String keyHeader, Map<String, String> headers) {
        return new HttpLongPollTransport(new HttpLongPollTransport.Config(URI.create(url), null, key, keyHeader,
                headers, "w-1", Duration.ofSeconds(2), Duration.ofSeconds(5)));
    }

    private RemoteTask receiveOne() throws Exception {
        var tasks = transport.receive(List.of("payments"), 1, Duration.ofSeconds(30), Duration.ofSeconds(2));
        assertThat(tasks).hasSize(1);
        return tasks.get(0);
    }

    @Test
    void activatesWithItsCredentialsAndReadsTheTasks() throws Exception {
        var variables = new LinkedHashMap<String, Object>();
        variables.put("amount", "42");
        variables.put("lines", List.of(Map.of("sku", "A")));
        variables.put("note", null);
        var queued = engine.enqueue("payments", variables);

        var tasks = transport.receive(List.of("payments", "refunds"), 3, Duration.ofSeconds(45), Duration.ofSeconds(2));

        assertThat(tasks).hasSize(1);
        var task = tasks.get(0);
        assertThat(task.id()).isEqualTo(queued.id);
        assertThat(task.topic()).isEqualTo("payments");
        assertThat(task.processId()).isEqualTo("p-" + queued.id);
        assertThat(task.attempt()).isEqualTo(1);
        assertThat(task.delivery()).isEqualTo(1);
        assertThat(task.leaseToken()).isNotBlank();
        assertThat(task.deadline()).isEqualTo("2099-01-01T00:00:00Z");
        assertThat(task.variables()).containsExactly(new Variable("amount", "42"),
                new Variable("lines", "[{\"sku\":\"A\"}]"), new Variable("note", null));

        var request = engine.requestsTo("activate").get(0);
        assertThat(request.path()).isEqualTo("/workflow/api/workers/activate");
        assertThat(request.header("X-Api-Key")).isEqualTo("secret");
        assertThat(request.header("X-Gateway-Key")).isEqualTo("gw");
        assertThat(request.header("Content-Type")).isEqualTo("application/json");
        assertThat(request.body().path("workerId").asText()).isEqualTo("w-1");
        assertThat(request.body().path("topics").toString()).isEqualTo("[\"payments\",\"refunds\"]");
        assertThat(request.body().path("maxTasks").asInt()).isEqualTo(3);
        assertThat(request.body().path("leaseMs").asLong()).isEqualTo(45_000);
        assertThat(request.body().path("waitMs").asLong()).isEqualTo(2_000);
    }

    @Test
    void aLongPollThatRunsOutAnswersNoTasks() throws Exception {
        assertThat(transport.receive(List.of("payments"), 1, Duration.ofSeconds(30), Duration.ofMillis(200))).isEmpty();
    }

    @Test
    void theApiKeyGoesInTheConfiguredHeaderAndNoneIsSentWhenBlank() throws Exception {
        var custom = transport(engine.url() + "/", "k2", "X-Taller-Clave", Map.of());
        custom.receive(List.of("payments"), 1, Duration.ofSeconds(30), Duration.ZERO);
        var anonymous = transport(engine.url(), " ", null, null);
        anonymous.receive(List.of("payments"), 1, Duration.ofSeconds(30), Duration.ZERO);

        var requests = engine.requestsTo("activate");
        assertThat(requests.get(0).header("X-Taller-Clave")).isEqualTo("k2");
        assertThat(requests.get(0).header("X-Api-Key")).isNull();
        assertThat(requests.get(0).path()).isEqualTo("/workflow/api/workers/activate");
        assertThat(requests.get(1).header("X-Api-Key")).isNull();
    }

    @Test
    void aCustomApiPathIsHonoured() throws Exception {
        var behindAGateway = new HttpLongPollTransport(new HttpLongPollTransport.Config(URI.create(engine.url()),
                "engine/workers/", null, null, null, "w", null, null));
        assertThatThrownBy(() -> behindAGateway.receive(List.of("t"), 1, Duration.ofSeconds(5), Duration.ZERO))
                .isInstanceOf(RemoteTransportException.class)
                .hasMessageContaining("HTTP 404");
        assertThat(engine.requests.get(0).path()).isEqualTo("/engine/workers/activate");
        assertThat(behindAGateway.describe()).isEqualTo("HTTP long-polling to " + engine.url() + "/engine/workers");
    }

    @Test
    void stoppingDeactivatesTheWorkerAndATaskCanBeGivenBackWithItsLeaseToken() throws Exception {
        engine.enqueue("payments", Map.of());
        var task = receiveOne();

        transport.deactivate();
        transport.release(task);

        var deactivate = engine.requestsTo("deactivate");
        assertThat(deactivate).hasSize(1);
        assertThat(deactivate.get(0).body().path("workerId").asText()).isNotBlank();
        var release = engine.requestsTo("release");
        assertThat(release.get(0).path()).isEqualTo("/workflow/api/workers/tasks/" + task.id() + "/release");
        assertThat(release.get(0).body().path("leaseToken").asText()).isEqualTo(task.leaseToken());

        var old = new HttpLongPollTransport(new HttpLongPollTransport.Config(URI.create(engine.url()),
                "before-2.51/", null, null, null, "w", null, null));
        assertThatThrownBy(old::deactivate).as("an engine without the call: the worker logs it and goes on")
                .isInstanceOf(RemoteTransportException.class).hasMessageContaining("HTTP 404");
    }

    @Test
    void completesWithTheAttemptAndTheVariablesAsStrings() throws Exception {
        engine.enqueue("payments", Map.of());
        var task = receiveOne();

        var outcome = transport.complete(task, List.of(new Variable("chargeId", "ch-1"),
                new Variable("total", "42.5"), new Variable("nothing", null)));

        assertThat(outcome).isEqualTo(ReplyOutcome.ACCEPTED);
        var body = engine.completed.get(task.id());
        assertThat(body.path("attempt").asInt()).isEqualTo(1);
        assertThat(body.path("variables").path("chargeId").asText()).isEqualTo("ch-1");
        assertThat(body.path("variables").path("total").isTextual()).isTrue();
        assertThat(body.path("variables").path("nothing").isNull()).isTrue();
    }

    @Test
    void aReplyTheEngineNoLongerWantsIsGone() throws Exception {
        engine.enqueue("payments", Map.of());
        var task = receiveOne();
        engine.cancel(task.id());
        assertThat(transport.complete(task, List.of())).isEqualTo(ReplyOutcome.GONE);

        var unknown = new RemoteTask("nope", "p", "wf", "s", null, "payments", List.of(), 1, 1, "t", null);
        assertThat(transport.fail(unknown, "X")).isEqualTo(ReplyOutcome.GONE);

        var stale = new RemoteTask(task.id(), "p", "wf", "s", null, "payments", List.of(), null, 1, "t", null);
        engine.tasks.get(task.id()).cancelled = false;
        assertThat(transport.complete(stale, null)).isEqualTo(ReplyOutcome.GONE);
        assertThat(engine.requestsTo("complete").get(1).body().path("attempt").isNull()).isTrue();
    }

    @Test
    void aFailureCarriesTheReasonAsCodeAndTheFinalMarkerAsRetryableFalse() throws Exception {
        engine.enqueue("payments", Map.of());
        engine.enqueue("payments", Map.of());
        engine.enqueue("payments", Map.of());
        var retryable = receiveOne();
        var fatal = receiveOne();
        var blank = receiveOne();

        assertThat(transport.fail(retryable, "GATEWAY_DOWN: try later")).isEqualTo(ReplyOutcome.ACCEPTED);
        assertThat(transport.fail(fatal, FailureMarkers.nonRetryable("CARD_INVALID: wrong number")))
                .isEqualTo(ReplyOutcome.ACCEPTED);
        assertThat(transport.fail(blank, null)).isEqualTo(ReplyOutcome.ACCEPTED);

        assertThat(engine.failed.get(retryable.id()).path("code").asText()).isEqualTo("GATEWAY_DOWN: try later");
        assertThat(engine.failed.get(retryable.id()).path("retryable").asBoolean()).isTrue();
        assertThat(engine.failed.get(fatal.id()).path("code").asText()).isEqualTo("CARD_INVALID: wrong number");
        assertThat(engine.failed.get(fatal.id()).path("retryable").asBoolean()).isFalse();
        assertThat(engine.failed.get(blank.id()).path("code").asText()).isEqualTo("ERROR");
    }

    @Test
    void heartbeatsExtendTheLeaseAndReportCancellationsAndLostLeases() throws Exception {
        engine.enqueue("payments", Map.of());
        var task = receiveOne();

        assertThat(transport.extend(task, Duration.ofSeconds(60))).isEqualTo(LeaseStatus.ACTIVE);
        var beat = engine.requestsTo("heartbeat").get(0).body();
        assertThat(beat.path("leaseToken").asText()).isEqualTo(task.leaseToken());
        assertThat(beat.path("extendMs").asLong()).isEqualTo(60_000);

        var otherLease = new RemoteTask(task.id(), "p", "wf", "s", null, "payments", List.of(), 1, 1, "stolen", null);
        assertThat(transport.extend(otherLease, Duration.ofSeconds(60))).isEqualTo(LeaseStatus.LOST);

        engine.cancel(task.id());
        assertThat(transport.extend(task, Duration.ofSeconds(60))).isEqualTo(LeaseStatus.CANCELLED);
        assertThat(transport.extend(task, Duration.ofSeconds(60))).as("dropped after the cancelled beat")
                .isEqualTo(LeaseStatus.LOST);

        engine.overrides.put("heartbeat", r -> Answer.of(409, "{\"reason\":\"CANCELLED\"}"));
        assertThat(transport.extend(task, Duration.ofSeconds(60))).isEqualTo(LeaseStatus.CANCELLED);
        engine.overrides.put("heartbeat", r -> Answer.of(500, "boom"));
        assertThatThrownBy(() -> transport.extend(task, Duration.ofSeconds(60)))
                .isInstanceOfSatisfying(RemoteTransportException.class, e -> {
                    assertThat(e.retryable()).isTrue();
                    assertThat(e.status()).isEqualTo(500);
                    assertThat(e.getMessage()).contains("heartbeat").contains("boom");
                });
    }

    @Test
    void anUnavailableEngineIsRetryableAndSaysWhenToComeBack() {
        engine.overrides.put("activate", r -> new Answer(503,
                "{\"type\":\"about:blank\",\"title\":\"Service Unavailable\",\"reason\":\"UNAVAILABLE\",\"detail\":\"busy\"}",
                Map.of("Retry-After", "2")));
        assertThatThrownBy(() -> transport.receive(List.of("payments"), 1, Duration.ofSeconds(30), Duration.ZERO))
                .isInstanceOfSatisfying(RemoteTransportException.class, e -> {
                    assertThat(e.retryable()).isTrue();
                    assertThat(e.retryAfter()).isEqualTo(Duration.ofSeconds(2));
                    assertThat(e.status()).isEqualTo(503);
                    assertThat(e.getMessage()).contains("UNAVAILABLE — busy — Service Unavailable");
                });

        engine.overrides.put("activate", r -> new Answer(429, "", Map.of("Retry-After", "soon")));
        assertThatThrownBy(() -> transport.receive(List.of("payments"), 1, Duration.ofSeconds(30), Duration.ZERO))
                .isInstanceOfSatisfying(RemoteTransportException.class, e -> {
                    assertThat(e.retryable()).isTrue();
                    assertThat(e.retryAfter()).isNull();
                });
    }

    @Test
    void aRefusedCredentialIsNotRetryableAndSaysWhatToCheck() throws Exception {
        engine.overrides.put("activate", r -> Answer.of(401,
                "{\"error\":\"falta la cabecera X-Taller-Clave con tu clave del taller, o no es válida\"}"));
        assertThatThrownBy(() -> transport.receive(List.of("payments"), 1, Duration.ofSeconds(30), Duration.ZERO))
                .isInstanceOfSatisfying(RemoteTransportException.class, e -> {
                    assertThat(e.retryable()).isFalse();
                    assertThat(e.getMessage()).contains("HTTP 401").contains("X-Taller-Clave")
                            .contains("api-key");
                });

        engine.enqueue("payments", Map.of());
        engine.overrides.remove("activate");
        var task = receiveOne();
        engine.overrides.put("complete", r -> Answer.of(400, "x".repeat(400)));
        assertThatThrownBy(() -> transport.complete(task, List.of()))
                .isInstanceOfSatisfying(RemoteTransportException.class, e -> {
                    assertThat(e.retryable()).isFalse();
                    assertThat(e.invalid()).as("it is the reply that is refused: the worker fails the task").isTrue();
                    assertThat(e.getMessage()).endsWith("…");
                });
        for (var status : List.of(413, 422)) {
            engine.overrides.put("complete", r -> Answer.of(status, "{\"reason\":\"REJECTED\"}"));
            assertThatThrownBy(() -> transport.complete(task, List.of())).as("HTTP " + status)
                    .isInstanceOfSatisfying(RemoteTransportException.class, e -> assertThat(e.invalid()).isTrue());
        }
        engine.overrides.put("complete", r -> Answer.of(403, "<html>forbidden</html>"));
        assertThatThrownBy(() -> transport.complete(task, List.of()))
                .hasMessageContaining("<html>forbidden</html>")
                .isInstanceOfSatisfying(RemoteTransportException.class, e -> assertThat(e.invalid()).isFalse());
    }

    @Test
    void anEngineThatIsNotThereIsARetryableNetworkError() {
        var nowhere = transport("http://127.0.0.1:" + FakeEngine.closedPort(), "k", null, Map.of());
        assertThatThrownBy(() -> nowhere.receive(List.of("payments"), 1, Duration.ofSeconds(30), Duration.ZERO))
                .isInstanceOfSatisfying(RemoteTransportException.class, e -> {
                    assertThat(e.retryable()).isTrue();
                    assertThat(e.status()).isZero();
                    assertThat(e.getMessage()).contains("ConnectException");
                });
        var task = new RemoteTask("t", "p", "wf", "s", null, "payments", List.of(), 1, 1, "l", null);
        assertThatThrownBy(() -> nowhere.extend(task, Duration.ofSeconds(1)))
                .isInstanceOf(RemoteTransportException.class);
    }

    @Test
    void aWaitingLongPollStopsWhenTheWorkerIsInterrupted() throws Exception {
        var failure = new AtomicReference<Throwable>();
        var poller = new Thread(() -> {
            try {
                transport.receive(List.of("payments"), 1, Duration.ofSeconds(30), Duration.ofSeconds(20));
            } catch (Throwable e) {
                failure.set(e);
            }
        });
        poller.start();
        Thread.sleep(300);
        poller.interrupt();
        poller.join(5_000);
        assertThat(poller.isAlive()).isFalse();
        assertThat(failure.get()).isInstanceOf(InterruptedException.class);
    }

    @Test
    void anInterruptedReplyIsNotRetryable() throws Exception {
        engine.enqueue("payments", Map.of());
        var task = receiveOne();
        engine.overrides.put("complete", r -> {
            try {
                Thread.sleep(3_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return null;
        });
        var failure = new AtomicReference<Throwable>();
        var replier = new Thread(() -> {
            try {
                transport.complete(task, List.of());
            } catch (Throwable e) {
                failure.set(e);
            }
        });
        replier.start();
        Thread.sleep(300);
        replier.interrupt();
        replier.join(5_000);
        assertThat(failure.get()).isInstanceOfSatisfying(RemoteTransportException.class,
                e -> assertThat(e.retryable()).isFalse());
    }

    @Test
    void theConfigurationIsCheckedUpFront() {
        assertThatThrownBy(() -> transport("localhost:8080", null, null, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("absolute http(s) URL");
        assertThatThrownBy(() -> transport("ftp://engine", null, null, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("http or https");
        assertThatThrownBy(() -> new HttpLongPollTransport.Config(null, null, null, null, null, "w", null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> transport("http://engine", null, null, Map.of("Host", "x")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("headers.Host");

        var config = new HttpLongPollTransport.Config(URI.create("https://engine"), " ", null, "", null, "w", null, null);
        assertThat(config.apiPath()).isEqualTo("/workflow/api/workers");
        assertThat(config.apiKeyHeader()).isEqualTo("X-Api-Key");
        assertThat(config.headers()).isEmpty();
        assertThat(config.connectTimeout()).isEqualTo(Duration.ofSeconds(10));
        assertThat(config.requestTimeout()).isEqualTo(Duration.ofSeconds(30));
        assertThat(new HttpLongPollTransport(config).describe())
                .isEqualTo("HTTP long-polling to https://engine/workflow/api/workers");
    }

    @Test
    void taskIdsAreEncodedInThePath() throws Exception {
        var task = new RemoteTask("a b/c", "p", "wf", "s", null, "payments", List.of(), 1, 1, "l", null);
        var request = transport.request("/tasks/" + java.net.URLEncoder.encode(task.id(),
                java.nio.charset.StandardCharsets.UTF_8).replace("+", "%20") + "/complete",
                FakeEngine.JSON.createObjectNode(), Duration.ofSeconds(1));
        assertThat(request.uri().getRawPath()).isEqualTo("/workflow/api/workers/tasks/a%20b%2Fc/complete");
        assertThat(transport.complete(task, List.of())).isEqualTo(ReplyOutcome.GONE);
    }

    @Test
    void reportsWhileRunningGoToTheirEndpointsWithTheAttempt() throws Exception {
        engine.enqueue("payments", Map.of());
        var task = receiveOne();

        assertThat(transport.log(task, io.mateu.workflow.dtos.MessageType.Warning, "slow gateway"))
                .isEqualTo(ReplyOutcome.ACCEPTED);
        assertThat(transport.resource(task, "Receipt", "https://pay.example.com/r/1")).isEqualTo(ReplyOutcome.ACCEPTED);
        assertThat(transport.variables(task, List.of(new Variable("progress", "50"), new Variable("none", null))))
                .isEqualTo(ReplyOutcome.ACCEPTED);

        assertThat(engine.reported).extracting(FakeEngine.Report::endpoint).containsExactly("log", "resources", "variables");
        var log = engine.reported.get(0).body();
        assertThat(log.path("attempt").asInt()).isEqualTo(1);
        assertThat(log.path("level").asText()).isEqualTo("Warning");
        assertThat(log.path("message").asText()).isEqualTo("slow gateway");
        var resource = engine.reported.get(1).body();
        assertThat(resource.path("name").asText()).isEqualTo("Receipt");
        assertThat(resource.path("url").asText()).isEqualTo("https://pay.example.com/r/1");
        var variables = engine.reported.get(2).body();
        assertThat(variables.path("variables").path("progress").asText()).isEqualTo("50");
        assertThat(variables.path("variables").path("none").isNull()).isTrue();
        assertThat(engine.requestsTo("log").get(0).path()).isEqualTo("/workflow/api/workers/tasks/" + task.id() + "/log");
        assertThat(engine.requestsTo("log").get(0).header("X-Api-Key")).isEqualTo("secret");
        // still the worker's: it can complete afterwards
        assertThat(transport.complete(task, List.of())).isEqualTo(ReplyOutcome.ACCEPTED);
    }

    @Test
    void aReportTheEngineNoLongerWantsIsGoneAndAnUnavailableOneRetryable() throws Exception {
        engine.enqueue("payments", Map.of());
        var task = receiveOne();
        engine.cancel(task.id());
        assertThat(transport.log(task, io.mateu.workflow.dtos.MessageType.Info, "x")).isEqualTo(ReplyOutcome.GONE);

        engine.tasks.get(task.id()).cancelled = false;
        engine.overrides.put("variables", request -> Answer.of(503, "{\"reason\":\"UNAVAILABLE\"}"));
        assertThatThrownBy(() -> transport.variables(task, List.of(new Variable("a", "1"))))
                .isInstanceOf(RemoteTransportException.class)
                .satisfies(e -> assertThat(((RemoteTransportException) e).retryable()).isTrue());
    }

    @org.junit.jupiter.api.Test
    void aTaskCarriesTheInitiatorTheEngineSentAndNoneWhenItSentNone() throws Exception {
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        var withOne = HttpLongPollTransport.toTask(json.readTree("""
                {"id":"t1","processId":"p1","attempt":1,"delivery":1,
                 "initiator":{"type":"user","subject":"ana","roles":["agent"],"claims":{"tenant":"acme"}}}"""));
        var without = HttpLongPollTransport.toTask(json.readTree("{\"id\":\"t2\"}"));

        org.assertj.core.api.Assertions.assertThat(withOne.initiator().subject()).isEqualTo("ana");
        org.assertj.core.api.Assertions.assertThat(withOne.toRequested().initiator().claims())
                .containsEntry("tenant", "acme");
        org.assertj.core.api.Assertions.assertThat(without.initiator()).isNull();
    }

    @org.junit.jupiter.api.Test
    void aTaskSignedAtTheLeaseVerifiesAsTheWorkerReceivedIt() throws Exception {
        var keys = io.mateu.workflow.security.signing.SigningKeys.generated();
        var engineSide = new io.mateu.workflow.dtos.events.integration.TaskExecutionRequested("t1", "p1", "invoice",
                "charge", "charge", java.util.List.of(new io.mateu.workflow.dtos.Variable("b", "2"),
                new io.mateu.workflow.dtos.Variable("a", "1")), 1)
                .withInitiator(new io.mateu.workflow.security.Initiator("user", "ana", java.util.List.of("agent"), null, null));
        var assertion = io.mateu.workflow.security.signing.TaskAssertion.sign(keys, "eventconductor", "payments",
                engineSide, java.time.Duration.ofMinutes(5));
        var task = HttpLongPollTransport.toTask(new com.fasterxml.jackson.databind.ObjectMapper().readTree("""
                {"id":"t1","processId":"p1","workflowDefinitionId":"invoice","stepId":"charge","taskId":"charge",
                 "topic":"payments","variables":{"a":"1","b":"2"},"attempt":1,"delivery":1,
                 "initiator":{"type":"user","subject":"ana","roles":["agent"]},"assertion":"%s"}""".formatted(assertion)));

        var verifier = new io.mateu.workflow.security.signing.TaskAssertionVerifier(
                io.mateu.workflow.security.signing.TaskAssertionVerifier.Mode.ENFORCE, keys::publicJwks, "eventconductor",
                java.util.List.of("payments"), null, null);
        org.assertj.core.api.Assertions.assertThat(verifier.verify(task.toRequested()).valid()).isTrue();
        org.assertj.core.api.Assertions.assertThat(io.mateu.workflow.worker.remote.RemoteWorkers.engineJwks(properties("http://engine:8080/")))
                .isEqualTo("http://engine:8080/workflow/.well-known/jwks.json");
    }

    private static io.mateu.workflow.worker.remote.RemoteWorkerProperties properties(String url) {
        var properties = new io.mateu.workflow.worker.remote.RemoteWorkerProperties();
        properties.setUrl(url);
        return properties;
    }
}
