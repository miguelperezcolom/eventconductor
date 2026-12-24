package io.mateu.workflow;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Addresses written with percent-encoded letters, through the real Tomcat and filter chain: they reach the same
 * controllers, so an anonymous caller is still refused and the body limit still applies.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "eventconductor.security.enabled=true",
        "eventconductor.security.password=admin-password",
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

    @ParameterizedTest
    @ValueSource(strings = {"/rules/api", "/rules/%61pi", "/%72ules/api",
            "/actuator/env", "/actuator/%65nv", "/mateu/v3/sync", "/m%61teu/v3/sync"})
    void aProtectedEndpointRefusesAnAnonymousCallerHoweverItIsSpelled(String path) throws Exception {
        assertThat(send("GET", path, null)).as(path).isIn(400, 401);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/rules/webhooks/github", "/rules/%77ebhooks/github", "/rules/webhooks/%67ithub"})
    void theBodyLimitHoldsForEveryEncodedSpelling(String path) throws Exception {
        // The limit answers 413 with sendError, and the error page behind the chain turns that into 401; the signal
        // is the admin's: a small body gets past the chain, the same request over the limit does not.
        var admin = "Basic " + java.util.Base64.getEncoder().encodeToString("admin:admin-password".getBytes());
        var big = "{\"x\":\"" + "a".repeat(4096) + "\"}";
        assertThat(send("POST", path, "{}", "Authorization", admin)).as(path + " small").isNotIn(401, 413);
        assertThat(send("POST", path, big, "Authorization", admin)).as(path).isIn(401, 413);
        assertThat(send("POST", path, big)).as(path + " anonymous").isIn(401, 413);
    }
}
