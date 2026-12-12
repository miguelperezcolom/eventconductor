package io.mateu.workflow;

import org.junit.jupiter.api.Test;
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
 * An OpenAPI trigger's endpoint through the standalone app's real filter chain: the operation's API key gets
 * through the chain to the endpoint, which then decides — a request without the key is the endpoint's 401 (the
 * operation's security), not the chain's.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "eventconductor.security.enabled=true",
        "eventconductor.security.password=admin-password",
        "workflow.deployment.enabled=true",
        "workflow.deployment.api-keys.pipeline=pipeline-key",
        "workflow.openapi-triggers.enabled=true",
        "workflow.openapi-triggers.api-keys.reception=greeting-key",
})
class OpenApiTriggerSecurityTest {

    static final String YAML = """
            name: Greet
            triggers:
              - id: greet
                openapi: greetings-api.yaml
                operationId: greet
            steps:
              - id: start
                type: START
                name: Start
            """;

    @LocalServerPort int port;
    final HttpClient http = HttpClient.newHttpClient();

    HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    HttpResponse<String> greet(String key, String authorization) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/workflow/api/openapi/greet-api/greetings"))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString("{\"name\":\"Ana\"}"));
        if (key != null) request.header("X-Greeting-Key", key);
        if (authorization != null) request.header("Authorization", authorization);
        return send(request);
    }

    @Test
    void theOperationsApiKeyGetsThroughTheChainAndNothingElseStarts() throws Exception {
        var deployed = send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/workflow/api/definitions/greet-api"))
                .header("Content-Type", "text/plain").header("X-Api-Key", "pipeline-key")
                .PUT(HttpRequest.BodyPublishers.ofString(YAML)));
        assertThat(deployed.statusCode()).as(deployed.body()).isEqualTo(201);

        var started = greet("greeting-key", null);
        assertThat(started.statusCode()).as(started.body()).isEqualTo(202);
        assertThat(started.body()).contains("processId");

        var anonymous = greet(null, null);
        assertThat(anonymous.statusCode()).isEqualTo(401);
        assertThat(anonymous.body()).contains("security requirements"); // the endpoint's answer, not the chain's
        var admin = "Basic " + Base64.getEncoder().encodeToString("admin:admin-password".getBytes(StandardCharsets.UTF_8));
        assertThat(greet(null, admin).statusCode()).isEqualTo(401);
        assertThat(greet("guess", null).statusCode()).isEqualTo(401);
    }
}
