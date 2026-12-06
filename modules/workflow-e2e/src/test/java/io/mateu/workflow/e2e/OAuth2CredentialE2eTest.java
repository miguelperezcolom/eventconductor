package io.mateu.workflow.e2e;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.application.usecases.process.retry.RetryProcessCommand;
import io.mateu.workflow.application.usecases.stepexecution.update.UpdateStepExecutionCommand;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.integration.credentials.CredentialCipher;
import io.mateu.workflow.integration.credentials.CredentialService;
import io.mateu.workflow.integration.credentials.CredentialStatus;
import io.mateu.workflow.integration.credentials.CredentialsProperties;
import io.mateu.workflow.integration.credentials.DefinitionCredentialUsage;
import io.mateu.workflow.integration.credentials.InMemoryCredentialRepository;
import io.mateu.workflow.integration.credentials.InMemoryOAuth2Repository;
import io.mateu.workflow.integration.credentials.MasterKeyCredentialKeyProvider;
import io.mateu.workflow.integration.credentials.OAuth2Service;
import io.mateu.workflow.integration.credentials.StoreCredentialResolver;
import io.mateu.workflow.worker.api.Cancellations;
import io.mateu.workflow.worker.api.TaskDispatcher;
import io.mateu.workflow.worker.api.TaskRegistry;
import io.mateu.workflow.worker.api.TaskReplySink;
import io.mateu.workflow.worker.http.HostGuard;
import io.mateu.workflow.worker.http.HttpCallHandler;
import io.mateu.workflow.worker.http.HttpWorkerAutoConfiguration;
import io.mateu.workflow.worker.http.HttpWorkerProperties;
import io.mateu.workflow.worker.http.SecretResolver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * An {@code oauth2-authorization-code} credential end to end: consent (state + PKCE) against a local provider,
 * two HTTP_CALL steps on parallel branches that both find its access token about to expire — the engine refreshes
 * it once, the rotated refresh token replaces the old one, and both calls carry the new access token — and a grant
 * the user revoked: the step fails final with HTTP_CREDENTIAL and a message saying how to re-authorise; once
 * re-authorised, retrying the process completes it. No token appears in the process.
 */
class OAuth2CredentialE2eTest extends AbstractE2eTest {

    static final String CLIENT_ID = "hotel-sheets-client";
    static final String CLIENT_SECRET = "very-secret-client-secret";

    @Autowired WorkflowDefinitionRepository definitions;

    HttpServer api;
    HttpServer idp;
    final List<String> authorizations = new CopyOnWriteArrayList<>();
    final AtomicInteger refreshes = new AtomicInteger();
    final AtomicInteger tokenSequence = new AtomicInteger();
    final Set<String> validRefreshTokens = ConcurrentHashMap.newKeySet();
    final Map<String, String> challenges = new ConcurrentHashMap<>();
    final List<String> issuedTokens = new CopyOnWriteArrayList<>();
    /** The lifetime of a token granted at consent: one second, so the steps' first use has to refresh it. */
    volatile long consentExpiresIn = 1;

    CredentialService store;
    OAuth2Service oauth2;
    TaskDispatcher dispatcher;

    @BeforeEach
    void setUp() throws IOException {
        api = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        api.createContext("/sheets", exchange -> {
            authorizations.add(String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
            answer(exchange, 200, "{\"range\":\"A1:C1\"}");
        });
        api.setExecutor(Executors.newFixedThreadPool(4));
        api.start();
        idp = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        idp.createContext("/token", this::token);
        idp.setExecutor(Executors.newFixedThreadPool(4));
        idp.start();

        store = new CredentialService(new InMemoryCredentialRepository(),
                new CredentialCipher(MasterKeyCredentialKeyProvider.of(Base64.getEncoder().encodeToString(new byte[32]))),
                new DefinitionCredentialUsage(definitions), HttpClient.newHttpClient(), Clock.systemUTC());
        var oauth2Properties = new CredentialsProperties.OAuth2();
        oauth2Properties.setRedirectUri("https://engine.hotel.example/workflow/oauth2/callback");
        oauth2 = new OAuth2Service(store, new InMemoryOAuth2Repository(), HttpClient.newHttpClient(), oauth2Properties);
        oauth2.createApp(new OAuth2Service.NewApp("google", "Google Workspace", idpUrl() + "/authorize", idpUrl() + "/token",
                List.of("https://www.googleapis.com/auth/spreadsheets"), true, "basic",
                Map.of("access_type", "offline", "prompt", "consent"), List.of("127.0.0.1"), CLIENT_ID, CLIENT_SECRET), "ops");
        consent(oauth2.startAuthorization(new OAuth2Service.AuthorizationRequest("sheets-acme", "google",
                "Front desk sheets", null, null), "ops", null).authorizationUrl());
        assertThat(store.get("sheets-acme").status()).isEqualTo(CredentialStatus.ACTIVE);

        var properties = new HttpWorkerProperties();
        var sheets = new HttpWorkerProperties.Connection();
        sheets.setBaseUrl("http://127.0.0.1:" + api.getAddress().getPort() + "/sheets");
        properties.getConnections().put("sheets", sheets);
        var resolver = new StoreCredentialResolver(store);
        var handler = new HttpCallHandler(properties, new SecretResolver(name -> null),
                new HostGuard(List.of(), InetAddress::getAllByName), null, () -> resolver);
        var sink = new TaskReplySink() {
            public void running(TaskExecutionRequested task) { }
            public void completed(TaskExecutionRequested task, List<Variable> variables) {
                updateStepExecutionUseCase.handle(new UpdateStepExecutionCommand(task.taskExecutionId(),
                        variables.stream().map(v -> new io.mateu.workflow.domain.aggregates.Variable(v.name(), v.value())).toList(),
                        "", StepExecutionStatus.COMPLETED));
            }
            public void failed(TaskExecutionRequested task, List<Variable> variables, String reason) {
                updateStepExecutionUseCase.handle(new UpdateStepExecutionCommand(task.taskExecutionId(),
                        List.of(), reason, StepExecutionStatus.ERROR));
            }
        };
        io.mateu.workflow.worker.api.TaskRegistration<?, ?> registration =
                new HttpWorkerAutoConfiguration().httpCallTaskRegistration(handler, properties);
        dispatcher = new TaskDispatcher(new TaskRegistry(List.of(registration)), sink, Cancellations.NONE,
                new ObjectMapper(), true);
    }

    @AfterEach
    void stop() {
        api.stop(0);
        idp.stop(0);
    }

    @Test
    void twoParallelStepsRefreshTheGrantOnceAndCarryOnlyTheNewAccessToken() throws Exception {
        var requests = new ConcurrentHashMap<String, TaskExecutionRequested>();
        worker.on("append-booking", (request, callback, invocation) -> requests.put("a", request));
        worker.on("update-availability", (request, callback, invocation) -> requests.put("b", request));
        var firstRefreshToken = Set.copyOf(validRefreshTokens);

        createProcess("http-oauth2-credential", "oa-1", new Variable("bookingId", "B-1"));
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(requests).containsOnlyKeys("a", "b"));

        // Both steps' tasks reach the HTTP worker at the same moment; the token endpoint is slow.
        idpDelayMillis = 300;
        var barrier = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var futures = requests.values().stream().map(request -> pool.submit(() -> {
                barrier.await();
                dispatcher.dispatch(request);
                return null;
            })).toList();
            for (var future : futures) {
                future.get();
            }
        } finally {
            pool.shutdownNow();
        }

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(process("oa-1").getStatus()).isEqualTo(ProcessStatus.COMPLETED));
        assertThat(refreshes).hasValue(1);
        var refreshed = issuedTokens.get(issuedTokens.size() - 1);
        assertThat(authorizations).containsExactly("Bearer " + refreshed, "Bearer " + refreshed);
        // The provider rotated the refresh token: the old one is dead, the store holds the new one.
        assertThat(validRefreshTokens).hasSize(1).doesNotContainAnyElementsOf(firstRefreshToken);
        var everything = process("oa-1").getVariables().toString() + logsOf("oa-1");
        for (var token : issuedTokens) {
            assertThat(everything).doesNotContain(token);
        }
        assertThat(everything).doesNotContain("rt-").doesNotContain(CLIENT_SECRET);
    }

    @Test
    void aRevokedGrantFailsTheStepFinalUntilAPersonReauthorisesIt() {
        worker.on("append-booking", (request, callback, invocation) -> dispatcher.dispatch(request));
        worker.on("update-availability", (request, callback, invocation) -> dispatcher.dispatch(request));
        validRefreshTokens.clear(); // the hotel's admin removed the app's access in their Google account

        createProcess("http-oauth2-credential", "oa-2", new Variable("bookingId", "B-2"));

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(process("oa-2").getStatus()).isEqualTo(ProcessStatus.ERROR));
        assertThat(authorizations).isEmpty();
        assertThat(store.get("sheets-acme").status()).isEqualTo(CredentialStatus.NEEDS_REAUTH);
        assertThat(errorsOf("oa-2")).anyMatch(error -> error.contains("HTTP_CREDENTIAL")
                && error.contains("needs re-authorisation") && error.contains("invalid_grant")
                && error.contains("/workflow/api/credentials/sheets-acme/reauthorize"));
        assertThat(refreshes).hasValue(1);

        consentExpiresIn = 3600;
        consent(oauth2.reauthorize("sheets-acme", null, "ops", null).authorizationUrl());
        retryProcessUseCase.handle(new RetryProcessCommand(process("oa-2").getId()));

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(process("oa-2").getStatus()).isEqualTo(ProcessStatus.COMPLETED));
        assertThat(store.get("sheets-acme").status()).isEqualTo(CredentialStatus.ACTIVE);
        assertThat(authorizations).isNotEmpty().allMatch(header -> header.startsWith("Bearer at-"));
    }

    // ------------------------------------------------------------------------------ the provider

    volatile long idpDelayMillis = 0;

    private String idpUrl() {
        return "http://127.0.0.1:" + idp.getAddress().getPort();
    }

    /** The user consents on the provider's page; the browser comes back to the engine's callback. */
    private void consent(String authorizationUrl) {
        var query = query(URI.create(authorizationUrl).getRawQuery());
        assertThat(query).containsEntry("client_id", CLIENT_ID).containsEntry("code_challenge_method", "S256");
        var code = "code-" + tokenSequence.incrementAndGet();
        challenges.put(code, query.get("code_challenge"));
        var completion = oauth2.complete(query.get("state"), code, null, null, null);
        assertThat(completion.authorized()).as(completion.message()).isTrue();
    }

    private void token(HttpExchange exchange) throws IOException {
        try {
            if (idpDelayMillis > 0) {
                Thread.sleep(idpDelayMillis);
            }
            var expected = "Basic " + Base64.getEncoder().encodeToString((CLIENT_ID + ":" + CLIENT_SECRET).getBytes(StandardCharsets.UTF_8));
            if (!expected.equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                answer(exchange, 401, "{\"error\":\"invalid_client\"}");
                return;
            }
            var form = query(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            long expiresIn = 3600;
            if ("authorization_code".equals(form.get("grant_type"))) {
                expiresIn = consentExpiresIn;
                var challenge = challenges.remove(form.get("code"));
                if (challenge == null || !challenge.equals(s256(form.get("code_verifier")))) {
                    answer(exchange, 400, "{\"error\":\"invalid_grant\"}");
                    return;
                }
            } else {
                refreshes.incrementAndGet();
                if (!validRefreshTokens.remove(form.get("refresh_token"))) {
                    answer(exchange, 400, "{\"error\":\"invalid_grant\",\"error_description\":\"Token has been expired or revoked.\"}");
                    return;
                }
            }
            var n = tokenSequence.incrementAndGet();
            issuedTokens.add("at-" + n);
            validRefreshTokens.add("rt-" + n);
            answer(exchange, 200, "{\"access_token\":\"at-" + n + "\",\"token_type\":\"Bearer\",\"expires_in\":"
                    + expiresIn + ",\"refresh_token\":\"rt-" + n + "\"}");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            exchange.close();
        }
    }

    private static String s256(String verifier) {
        try {
            return verifier == null ? null : Base64.getUrlEncoder().withoutPadding().encodeToString(
                    java.security.MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static void answer(HttpExchange exchange, int status, String body) throws IOException {
        var bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static Map<String, String> query(String raw) {
        var out = new LinkedHashMap<String, String>();
        for (var pair : raw.split("&")) {
            var eq = pair.indexOf('=');
            out.put(URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8),
                    URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
        }
        return out;
    }
}
