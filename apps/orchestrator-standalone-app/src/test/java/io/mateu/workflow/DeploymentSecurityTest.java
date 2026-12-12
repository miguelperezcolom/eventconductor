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
 * The deployment API through the standalone app's real filter chain: an API key gets through it, HTTP Basic
 * users are authenticated by it and then need the deploy role, and nothing gets in anonymously.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "eventconductor.security.enabled=true",
        "eventconductor.security.password=admin-password",
        "eventconductor.security.users.ci.password={bcrypt}" + DeploymentSecurityTest.CI_HASH,
        "eventconductor.security.users.ci.roles=eventconductor-deployer",
        "workflow.deployment.enabled=true",
        "workflow.deployment.required-roles=eventconductor-deployer",
        "workflow.deployment.api-keys.pipeline=pipeline-key",
})
class DeploymentSecurityTest {

    /** BCrypt of "ci-password". */
    static final String CI_HASH = "$2a$10$UP.W8qPZjprYuIAqhFBvFOJGlnpNSTQpADo2sAlgQoM5Zgil3i.oK";

    static final String YAML = """
            name: Hola
            steps:
              - id: start
                type: START
                name: Start
            """;

    @LocalServerPort int port;
    final HttpClient http = HttpClient.newHttpClient();

    int put(String id, String authorization, String apiKey) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/workflow/api/definitions/" + id))
                .header("Content-Type", "text/plain").PUT(HttpRequest.BodyPublishers.ofString(YAML));
        if (authorization != null) request.header("Authorization", authorization);
        if (apiKey != null) request.header("X-Api-Key", apiKey);
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    static String basic(String user, String password) {
        return "Basic " + Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void anonymousIsRefused() throws Exception {
        assertThat(put("anon", null, null)).isEqualTo(401);
    }

    @Test
    void theDeploymentApiKeyGetsThroughTheChain() throws Exception {
        assertThat(put("by-key", null, "pipeline-key")).isEqualTo(201);
    }

    @Test
    void aBasicUserWithTheDeployRoleDeploysAndOneWithoutIsForbidden() throws Exception {
        assertThat(put("by-ci", basic("ci", "ci-password"), null)).isEqualTo(201);
        assertThat(put("by-admin", basic("admin", "admin-password"), null)).isEqualTo(403);
        assertThat(put("bad-password", basic("ci", "wrong"), null)).isEqualTo(401);
    }
}
