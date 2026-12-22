package io.mateu.workflow;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * HTTP workers through the standalone app's real filter chain: a worker key gets to the worker API (and only to
 * it), and a request without one is authenticated by the chain as before.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "eventconductor.security.enabled=true",
        "eventconductor.security.password=admin-password",
        "workflow.workers.http.enabled=true",
        "workflow.workers.http.topics=payments",
        "workflow.workers.http.api-keys.billing=billing-worker-key",
})
class HttpWorkerSecurityTest {

    @LocalServerPort int port;
    final HttpClient http = HttpClient.newHttpClient();

    int post(String path, String body, String apiKey, String authorization) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        if (apiKey != null) request.header("X-Api-Key", apiKey);
        if (authorization != null) request.header("Authorization", authorization);
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    static final String ACTIVATE = """
            {"workerId":"w1","topics":["payments"],"maxTasks":1,"leaseMs":10000,"waitMs":0}""";

    @Test
    void aWorkerKeyReachesTheWorkerApi() throws Exception {
        assertThat(post("/workflow/api/workers/activate", ACTIVATE, "billing-worker-key", null)).isEqualTo(200);
    }

    @Test
    void withoutAWorkerKeyTheChainStillAuthenticates() throws Exception {
        assertThat(post("/workflow/api/workers/activate", ACTIVATE, null, null)).isEqualTo(401);
        assertThat(post("/workflow/api/workers/activate", ACTIVATE, "not-a-key", null)).isEqualTo(401);
        assertThat(post("/workflow/api/workers/activate", ACTIVATE, null,
                DeploymentSecurityTest.basic("admin", "admin-password"))).isEqualTo(200);
    }

    @Test
    void aWorkerKeyOpensNothingButTheWorkerApi() throws Exception {
        assertThat(post("/workflow/api/messages", "{\"messageName\":\"m\",\"correlationKey\":\"k\"}",
                "billing-worker-key", null)).isEqualTo(401);
        assertThat(post("/workflow/api/workers/../processes", "{}", "billing-worker-key", null)).isNotEqualTo(200);
    }
}
