package io.mateu.workflow.e2e;

import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.dtos.events.integration.ProcessCreationRequested;
import io.mateu.workflow.e2e.support.AbstractJpaE2eTest;
import io.mateu.workflow.e2e.support.TestWorker;
import io.mateu.workflow.infra.in.async.processupstreamevent.ProcessUpstreamEventCommand;
import io.mateu.workflow.infra.security.WorkerTokenExchange;
import io.mateu.workflow.security.AuthorizationContext;
import io.mateu.workflow.security.signing.SigningKeys;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tokens on behalf of the initiator, on JPA (design/security-context.md, phase 4): the engine sends a user
 * initiator's signed statement with every task, and exchanges it itself for a worker that presents the task's
 * assertion — at a fake RFC 8693 token endpoint that checks what the identity provider would.
 */
class TokenExchangeJpaE2eTest extends AbstractJpaE2eTest {

    static final List<Map<String, String>> EXCHANGES = new CopyOnWriteArrayList<>();
    static final HttpServer IDP = idp();

    static HttpServer idp() {
        try {
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/token", exchange -> {
                var form = new java.util.LinkedHashMap<String, String>();
                for (var pair : new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8).split("&")) {
                    var kv = pair.split("=", 2);
                    form.put(kv[0], URLDecoder.decode(kv.length > 1 ? kv[1] : "", StandardCharsets.UTF_8));
                }
                EXCHANGES.add(form);
                String sub;
                try {
                    sub = SignedJWT.parse(form.get("subject_token")).getJWTClaimsSet().getSubject();
                } catch (Exception e) {
                    sub = "?";
                }
                var body = ("{\"access_token\":\"" + form.get("audience") + "-for-" + sub + "\",\"expires_in\":300}")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
            });
            server.start();
            return server;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @AfterAll
    static void stopIdp() {
        IDP.stop(0);
    }

    @DynamicPropertySource
    static void exchange(DynamicPropertyRegistry registry) {
        registry.add("workflow.security.initiator-tokens.enabled", () -> "true");
        registry.add("workflow.security.initiator-tokens.audience", () -> "https://idp.example/realms/acme");
        registry.add("workflow.security.token-exchange.token-uri", () -> "http://127.0.0.1:" + IDP.getAddress().getPort() + "/token");
        registry.add("workflow.security.token-exchange.client-id", () -> "eventconductor");
        registry.add("workflow.security.token-exchange.client-secret", () -> "s3cret");
        registry.add("workflow.security.token-exchange.allowed-audiences", () -> "orders-api");
    }

    @Autowired WorkerTokenExchange exchange;
    @Autowired SigningKeys engineKeys;

    private io.mateu.workflow.dtos.events.integration.TaskExecutionRequested taskOf(String businessKey) {
        return worker.received().stream().filter(t -> process(businessKey).getId().equals(t.processId()))
                .findFirst().orElseThrow();
    }

    private io.mateu.workflow.dtos.events.integration.TaskExecutionRequested awaitTaskOf(String businessKey) {
        org.awaitility.Awaitility.await().atMost(TIMEOUT).until(() -> processOpt(businessKey).isPresent()
                && worker.received().stream().anyMatch(t -> process(businessKey).getId().equals(t.processId())));
        return taskOf(businessKey);
    }

    @Test
    void aUsersTaskCarriesTheEnginesStatementOfWhoItIsAndTheEngineExchangesItForTheWorker() throws Exception {
        // The worker asks while it is working on the task: the task is still running.
        worker.on("child-work", TestWorker.deferForever());
        processUpstreamEventUseCase.handle(new ProcessUpstreamEventCommand(new ProcessCreationRequested("child-flow",
                "obo-1", List.of(), null, new AuthorizationContext("ana", List.of(), List.of("agent"), Map.of()))));
        var task = awaitTaskOf("obo-1");

        var statement = SignedJWT.parse(task.initiatorToken());
        assertThat(statement.getJWTClaimsSet().getSubject()).isEqualTo("ana");
        assertThat(statement.getJWTClaimsSet().getAudience()).containsExactly("https://idp.example/realms/acme");
        assertThat(statement.verify(new com.nimbusds.jose.crypto.ECDSAVerifier(
                (com.nimbusds.jose.jwk.ECKey) engineKeys.publicJwks().getKeyByKeyId(statement.getHeader().getKeyID())))).isTrue();

        var token = exchange.exchange(task.assertion(), "orders-api", List.of("orders:read"));

        assertThat(token.accessToken()).isEqualTo("orders-api-for-ana");
        assertThat(token.expiresIn()).isPositive();
        assertThat(EXCHANGES.getLast()).containsEntry("grant_type", "urn:ietf:params:oauth:grant-type:token-exchange")
                .containsEntry("audience", "orders-api").containsEntry("scope", "orders:read");
    }

    /**
     * A task's assertion stays valid for as long as a task may take, which is far longer than most do — so it is
     * not enough to hold one: once the task has ended, nobody gets a token on behalf of its initiator with it.
     */
    @Test
    void theAssertionOfATaskThatHasEndedGetsNoToken() {
        worker.on("child-work", TestWorker.succeed());
        processUpstreamEventUseCase.handle(new ProcessUpstreamEventCommand(new ProcessCreationRequested("child-flow",
                "obo-done", List.of(), null, new AuthorizationContext("ana", List.of(), List.of("agent"), Map.of()))));
        awaitStatus("obo-done", ProcessStatus.COMPLETED);
        var task = taskOf("obo-done");
        int before = EXCHANGES.size();

        assertThatThrownBy(() -> exchange.exchange(task.assertion(), "orders-api", List.of("orders:read")))
                .isInstanceOfSatisfying(WorkerTokenExchange.Refused.class, e -> {
                    assertThat(e.code()).isEqualTo("TASK_FINISHED");
                    assertThat(e.status()).isEqualTo(409);
                });
        assertThat(EXCHANGES).hasSize(before);
    }

    @Test
    void noTokenForAProcessWithNoUserForAnAudienceNotAllowedOrWithAForgedAssertion() {
        worker.on("child-work", TestWorker.deferForever());
        processUpstreamEventUseCase.handle(new ProcessUpstreamEventCommand(new ProcessCreationRequested("child-flow",
                "obo-system", List.of(), null, AuthorizationContext.SYSTEM)));
        var task = awaitTaskOf("obo-system");
        assertThat(task.initiatorToken()).isNull();

        assertThatThrownBy(() -> exchange.exchange(task.assertion(), "orders-api", List.of()))
                .isInstanceOfSatisfying(WorkerTokenExchange.Refused.class, e -> assertThat(e.code()).isEqualTo("NO_INITIATOR"));
        assertThatThrownBy(() -> exchange.exchange(task.assertion(), "payroll-api", List.of()))
                .isInstanceOfSatisfying(WorkerTokenExchange.Refused.class, e -> assertThat(e.code()).isEqualTo("AUDIENCE_NOT_ALLOWED"));
        var forged = io.mateu.workflow.security.signing.TaskAssertion.sign(SigningKeys.generated(), "eventconductor", null,
                task.withInitiator(new io.mateu.workflow.security.Initiator("user", "ceo", List.of(), List.of(), Map.of())),
                java.time.Duration.ofMinutes(5));
        assertThatThrownBy(() -> exchange.exchange(forged, "orders-api", List.of()))
                .isInstanceOfSatisfying(WorkerTokenExchange.Refused.class, e -> assertThat(e.code()).isEqualTo("TASK_ASSERTION_INVALID"));
    }
}
