package io.mateu.workflow;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Addresses written with percent-encoded letters, through the real Tomcat and filter chain: Tomcat and Spring decode
 * them and reach the same controller, so every rule in front of it must hold for them too — the protected endpoints
 * stay protected for an anonymous caller, the rules that let a request through on its path (a worker key, a signed
 * webhook) do not open for an encoded spelling, and the body limit still applies.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "eventconductor.security.enabled=true",
        "eventconductor.security.password=admin-password",
        "workflow.workers.http.enabled=true",
        "workflow.workers.http.topics=payments",
        "workflow.workers.http.api-keys.billing=billing-worker-key",
        "workflow.rest.max-body-bytes=1024",
})
class EncodedPathSecurityTest {

    @LocalServerPort int port;
    final HttpClient http = HttpClient.newHttpClient();

    int send(String method, String path, String body, String... headers) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        for (int i = 0; i < headers.length; i += 2) request.header(headers[i], headers[i + 1]);
        return http.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    static String admin() {
        return "Basic " + Base64.getEncoder().encodeToString("admin:admin-password".getBytes(StandardCharsets.UTF_8));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "/workflow/api/processes", "/workflow/api/%70rocesses", "/workflow/%61pi/processes", "/%77orkflow/%61pi/%70rocesses",
            "/workflow/api/definitions", "/workflow/api/%64efinitions",
            "/actuator/env", "/actuator/%65nv", "/%61ctuator/env",
    })
    void aProtectedEndpointRefusesAnAnonymousCallerHoweverItIsSpelled(String path) throws Exception {
        assertThat(send("GET", path, null)).as(path).isIn(400, 401);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/workflow/api/%77orkers/activate", "/workflow/%61pi/workers/activate", "/%77orkflow/api/workers/activate"})
    void theWorkerKeyRuleDoesNotOpenAnythingForAnEncodedSpelling(String path) throws Exception {
        // The key opens the worker API under its plain spelling only (HttpWorkerSecurityTest); an encoded one is
        // judged like any other request: no Basic credentials, no entry. It fails closed.
        var activate = "{\"workerId\":\"w1\",\"topics\":[\"payments\"],\"maxTasks\":1,\"leaseMs\":10000,\"waitMs\":0}";
        assertThat(send("POST", path, activate, "X-Api-Key", "billing-worker-key")).as(path).isIn(400, 401);
        assertThat(send("POST", path, activate, "X-Api-Key", "not-a-key")).as(path).isIn(400, 401);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/workflow/api/processes", "/workflow/api/%70rocesses", "/workflow/%61pi/processes",
            "/%77orkflow/api/processes", "/workflow/webhooks/github", "/workflow/%77ebhooks/github", "/%77orkflow/webhooks/github"})
    void theBodyLimitHoldsForEveryEncodedSpelling(String path) throws Exception {
        // The limit answers 413 with sendError; the error page is rendered behind the chain, which answers that
        // dispatch with 401. So the signal is the admin's: a small body gets past the chain (whatever the endpoint
        // then says), and the same request with a body over the limit does not.
        var big = "{\"x\":\"" + "a".repeat(4096) + "\"}";
        assertThat(send("POST", path, "{}", "Authorization", admin())).as(path + " small").isNotIn(401, 413);
        assertThat(send("POST", path, big, "Authorization", admin())).as(path).isIn(401, 413);
        assertThat(send("POST", path, big)).as(path + " anonymous").isIn(401, 413);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/workflow/api/%2570rocesses", "/workflow/api/processes%2F..%2Fdefinitions", "/workflow/api;x=y/processes"})
    void aDoubleEncodedOrParameterisedSpellingIsRejected(String path) throws Exception {
        assertThat(send("GET", path, null)).as(path).isIn(400, 401);
    }
}
