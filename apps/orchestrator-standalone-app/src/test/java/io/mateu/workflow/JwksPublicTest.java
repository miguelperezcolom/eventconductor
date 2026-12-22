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
 * The engine's JWKS through the standalone app's real filter chain, with security on: it is public. Workers that
 * verify task assertions and an identity provider that verifies the engine's subject tokens fetch it without
 * credentials. The pre-2.53 chaos campaign found it behind HTTP Basic: every remote worker in enforce mode refused
 * every task, and Keycloak refused every token exchange.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "eventconductor.security.enabled=true",
        "eventconductor.security.password=admin-password",
        "workflow.security.signing.enabled=true",
        "workflow.security.signing.issuer=eventconductor-test",
})
class JwksPublicTest {

    @LocalServerPort int port;
    final HttpClient http = HttpClient.newHttpClient();

    HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void theJwksIsServedWithoutCredentials() throws Exception {
        var response = get("/workflow/.well-known/jwks.json");
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("\"keys\"").doesNotContain("\"d\"");
    }

    @Test
    void theRestStillNeedsThem() throws Exception {
        assertThat(get("/workflow/api/processes").statusCode()).isEqualTo(401);
    }
}
