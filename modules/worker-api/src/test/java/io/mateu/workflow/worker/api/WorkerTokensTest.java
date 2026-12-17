package io.mateu.workflow.worker.api;

import com.sun.net.httpserver.HttpServer;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import io.mateu.workflow.security.Initiator;
import io.mateu.workflow.security.signing.TokenExchanger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** eventconductor.worker.token-exchange.*, and the engine-mediated exchange over HTTP. */
class WorkerTokensTest {

    static final Initiator ANA = new Initiator(Initiator.USER, "ana", null, null, null);

    HttpServer server;
    final AtomicInteger hits = new AtomicInteger();
    final AtomicReference<String> lastBody = new AtomicReference<>();
    final AtomicReference<String> lastKey = new AtomicReference<>();
    volatile int status = 200;
    volatile String answer = "{\"accessToken\":\"at-1\",\"expiresIn\":300}";

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/workflow/api/workers/token-exchange", exchange -> {
            hits.incrementAndGet();
            lastBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            lastKey.set(exchange.getRequestHeaders().getFirst("X-Api-Key"));
            var body = answer.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    String engine() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/";
    }

    static TaskExecutionRequested task(Initiator initiator, String assertion) {
        var task = new TaskExecutionRequested("tx-1", "p-1", "wf-1", "step-a", "call@1", List.of()).withInitiator(initiator);
        return assertion == null ? task : task.withAssertion(assertion);
    }

    @Test
    void theEngineExchangesForTheTaskAndTheTokenIsCached() {
        var tokens = new EngineTaskTokens(engine(), "k-1");
        assertThat(tokens.tokenFor(task(ANA, "jws"), "orders-api", List.of("orders:read"))).isEqualTo("at-1");
        assertThat(tokens.tokenFor(task(ANA, "jws"), "orders-api", List.of("orders:read"))).isEqualTo("at-1");
        assertThat(hits).hasValue(1);
        assertThat(lastKey.get()).isEqualTo("k-1");
        assertThat(lastBody.get()).contains("\"assertion\":\"jws\"").contains("\"audience\":\"orders-api\"");
        assertThat(new EngineTaskTokens(engine(), null).tokenFor(task(ANA, "jws"), "billing", null)).isEqualTo("at-1");
        assertThat(hits).hasValue(2);
    }

    @Test
    void refusalsAreClear() {
        var tokens = new EngineTaskTokens(engine(), null);
        assertThatThrownBy(() -> tokens.tokenFor(task(Initiator.SYSTEM, "jws"), "a", List.of()))
                .isInstanceOf(TaskTokens.NoInitiatorException.class);
        assertThatThrownBy(() -> tokens.tokenFor(task(ANA, null), "a", List.of()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("assertion");

        status = 422;
        answer = "{\"code\":\"NO_INITIATOR\"}";
        assertThatThrownBy(() -> tokens.tokenFor(task(ANA, "jws"), "a", List.of()))
                .isInstanceOf(TaskTokens.NoInitiatorException.class);
        status = 403;
        answer = "{\"code\":\"AUDIENCE_NOT_ALLOWED\",\"detail\":\"not allowed\"}";
        assertThatThrownBy(() -> tokens.tokenFor(task(ANA, "jws"), "b", List.of()))
                .isInstanceOfSatisfying(TokenExchanger.TokenExchangeException.class, e -> {
                    assertThat(e.status()).isEqualTo(403);
                    assertThat(e.getMessage()).contains("not allowed");
                });
        status = 500;
        answer = "not json";
        assertThatThrownBy(() -> tokens.tokenFor(task(ANA, "jws"), "c", List.of()))
                .isInstanceOfSatisfying(TokenExchanger.TokenExchangeException.class, e -> assertThat(e.status()).isZero());
        server.stop(0);
        assertThatThrownBy(() -> tokens.tokenFor(task(ANA, "jws"), "d", List.of()))
                .isInstanceOfSatisfying(TokenExchanger.TokenExchangeException.class, e -> assertThat(e.status()).isZero());
    }

    @Test
    void theModesBuildTheirExchangers() {
        var properties = new WorkerProperties();
        var exchange = properties.getTokenExchange();
        assertThat(exchange.getMode()).isEqualTo("none");
        assertThat(properties.taskTokens(engine(), "k")).isNull();
        exchange.setMode(null);
        assertThat(properties.taskTokens(engine(), "k")).isNull();

        exchange.setMode("direct");
        assertThatThrownBy(() -> properties.taskTokens(null, null)).hasMessageContaining("token-uri");
        exchange.setTokenUri("http://idp/token");
        exchange.setClientId("orders-worker");
        exchange.setClientSecret("s");
        assertThat(exchange.getTokenUri()).isEqualTo("http://idp/token");
        assertThat(exchange.getClientId()).isEqualTo("orders-worker");
        assertThat(exchange.getClientSecret()).isEqualTo("s");
        assertThat(properties.taskTokens(null, null)).isInstanceOf(DirectTaskTokens.class);

        exchange.setMode(" Engine ");
        assertThatThrownBy(() -> properties.taskTokens(null, null)).hasMessageContaining("engine-url");
        assertThat(properties.taskTokens(engine(), "k")).isInstanceOf(EngineTaskTokens.class);
        exchange.setEngineUrl(engine());
        exchange.setApiKey("k2");
        assertThat(exchange.getEngineUrl()).isEqualTo(engine());
        assertThat(exchange.getApiKey()).isEqualTo("k2");
        assertThat(properties.taskTokens(null, null)).isInstanceOf(EngineTaskTokens.class);

        exchange.setMode("magic");
        assertThatThrownBy(() -> properties.taskTokens(null, null)).hasMessageContaining("none, direct or engine");
    }

    @Test
    void aContextWithoutTokensSaysSo() {
        TaskContext bare = new TaskContext() {
            @Override
            public String taskExecutionId() { return "t"; }
            @Override
            public String processId() { return "p"; }
            @Override
            public String workflowDefinitionId() { return "wf"; }
            @Override
            public String stepId() { return "s"; }
            @Override
            public boolean isCancelled() { return false; }
            @Override
            public void progress(String message) { }
            @Override
            public void log(io.mateu.workflow.dtos.MessageType type, String message) { }
        };
        assertThatThrownBy(() -> bare.tokenFor("a")).isInstanceOf(UnsupportedOperationException.class);
        assertThat(bare.initiator()).isNull();
        assertThatThrownBy(() -> TaskTokens.NONE.tokenFor(task(ANA, null), "a", List.of()))
                .hasMessageContaining("token-exchange.mode");
    }
}
