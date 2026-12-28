package io.mateu.workflow.integration.credentials;

import com.sun.net.httpserver.HttpServer;
import io.mateu.workflow.worker.api.credentials.CredentialUnavailableException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * What a token endpoint's refusal does to an {@code oauth2-client-credentials} credential: only one that says the
 * client is not accepted calls for a person, and only about the secret it refused.
 */
class ClientCredentialsRefusalTest {

    private HttpServer endpoint;
    private volatile int status = 200;
    private volatile String body = "{\"access_token\":\"at\",\"expires_in\":3600}";
    /** The endpoint refuses the secret "old", once {@link #answer} opens. */
    private final CountDownLatch oldSecretArrived = new CountDownLatch(1);
    private final CountDownLatch answer = new CountDownLatch(1);
    private volatile boolean oldIsRetired;
    private CredentialService service;

    @BeforeEach
    void setUp() throws Exception {
        endpoint = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        endpoint.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        endpoint.createContext("/token", exchange -> {
            var basic = new String(Base64.getDecoder().decode(exchange.getRequestHeaders().getFirst("Authorization").substring(6)));
            int code = status;
            var text = body;
            if (oldIsRetired && basic.endsWith(":old")) {
                oldSecretArrived.countDown();
                try {
                    answer.await(8, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                code = 401;
                text = "{\"error\":\"invalid_client\"}";
            }
            var bytes = text.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(code, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        endpoint.start();
        service = new CredentialService(new InMemoryCredentialRepository(),
                new CredentialCipher(MasterKeyCredentialKeyProvider.of(CredentialCipherTest.KEY_B)), name -> List.of(),
                HttpClient.newHttpClient(), Clock.systemUTC());
        service.create(new CredentialService.NewCredential("crm", "oauth2-client-credentials", null, List.of("api.crm.com"),
                Map.of("tokenUri", "http://127.0.0.1:" + endpoint.getAddress().getPort() + "/token"),
                Map.of("clientId", "id", "clientSecret", "old")), "ana");
    }

    @AfterEach
    void stop() {
        answer.countDown();
        endpoint.stop(0);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "408 | {}", "429 | {\"error\":\"slow_down\"}", "403 | <html>blocked</html>", "503 | {}",
            "400 | {\"error\":\"temporarily_unavailable\"}", "200 | <html>maintenance</html>", "200 | {}"})
    void aRefusalThatMayPassIsRetried(int code, String text) {
        var good = body;
        status = code;
        body = text;
        assertThatThrownBy(() -> service.access("crm")).isInstanceOfSatisfying(CredentialUnavailableException.class,
                e -> assertThat(e.retryable()).isTrue());

        status = 200;
        body = good;
        assertThat(service.access("crm").token()).isEqualTo("at");
    }

    @ParameterizedTest
    @CsvSource({"400", "401"})
    void aRefusedClientNeedsAPerson(int code) {
        status = code;
        assertThatThrownBy(() -> service.access("crm")).isInstanceOfSatisfying(CredentialUnavailableException.class,
                e -> assertThat(e.retryable()).isFalse());
        assertThat(service.get("crm").status()).isEqualTo(CredentialStatus.NEEDS_REAUTH);
    }

    @Test
    void theLateRefusalOfTheOldSecretSaysNothingAboutTheNewOne() throws Exception {
        oldIsRetired = true;
        var call = CompletableFuture.supplyAsync(() -> service.access("crm").token());
        assertThat(oldSecretArrived.await(20, TimeUnit.SECONDS)).isTrue();
        service.rotate("crm", Map.of("clientId", "id", "clientSecret", "new"), "ana");
        answer.countDown();

        assertThat(call.get(20, TimeUnit.SECONDS)).as("the call goes on with the new secret").isEqualTo("at");
        assertThat(service.get("crm").status()).isEqualTo(CredentialStatus.ACTIVE);
    }

    @Test
    void aCredentialDisabledMeanwhileStaysDisabled() throws Exception {
        oldIsRetired = true;
        var call = CompletableFuture.supplyAsync(() -> service.access("crm").token());
        assertThat(oldSecretArrived.await(20, TimeUnit.SECONDS)).isTrue();
        service.disable("crm", "leaving them", "ana");
        answer.countDown();

        assertThatThrownBy(() -> call.get(20, TimeUnit.SECONDS)).hasRootCauseInstanceOf(CredentialUnavailableException.class);
        assertThat(service.get("crm").status()).isEqualTo(CredentialStatus.DISABLED);
    }
}
