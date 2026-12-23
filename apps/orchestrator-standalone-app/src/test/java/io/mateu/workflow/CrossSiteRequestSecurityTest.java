package io.mateu.workflow;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

/**
 * The standalone app's real filter chain against a request a browser sends for another site: with the HTTP Basic
 * credentials a signed-in operator's browser holds, a form-shaped cross-site POST is refused before it reaches
 * the API, while machine clients and the app's own pages are not affected.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "eventconductor.security.enabled=true",
        "eventconductor.security.password=admin-password",
        "eventconductor.security.trusted-origins=https://ops.example.com",
})
class CrossSiteRequestSecurityTest {

    static final String PATH = "/workflow/api/processes/no-such-process/cancel";

    @LocalServerPort int port;
    final HttpClient http = HttpClient.newHttpClient();

    int post(String contentType, String body, String... headers) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + PATH))
                .header("Authorization", "Basic " + Base64.getEncoder()
                        .encodeToString("admin:admin-password".getBytes(StandardCharsets.UTF_8)))
                .header("Content-Type", contentType)
                .POST(HttpRequest.BodyPublishers.ofString(body));
        for (int i = 0; i < headers.length; i += 2) {
            request.header(headers[i], headers[i + 1]);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    @Test
    void aCrossSiteFormPostWithBasicCredentialsIsRefused() throws Exception {
        assertThat(post("application/x-www-form-urlencoded", "x=1",
                "Sec-Fetch-Site", "cross-site", "Origin", "https://evil.example")).isEqualTo(403);
        assertThat(post("text/plain", "x=1", "Sec-Fetch-Site", "same-site", "Origin", "https://x.example")).isEqualTo(403);
        // an older browser: no fetch metadata, but an Origin that is not this host
        assertThat(post("application/x-www-form-urlencoded", "x=1", "Origin", "https://evil.example")).isEqualTo(403);
        assertThat(post("application/x-www-form-urlencoded", "x=1", "Origin", "null")).isEqualTo(403);
    }

    @Test
    void machineClientsAndTheAppsOwnPagesStillReachIt() throws Exception {
        assertThat(post("application/x-www-form-urlencoded", "x=1")).isEqualTo(404);
        assertThat(post("application/x-www-form-urlencoded", "x=1", "Sec-Fetch-Site", "same-origin"))
                .isEqualTo(404);
        assertThat(post("application/x-www-form-urlencoded", "x=1", "Origin", "http://127.0.0.1:" + port))
                .isEqualTo(404);
        assertThat(post("application/x-www-form-urlencoded", "x=1",
                "Sec-Fetch-Site", "cross-site", "Origin", "https://ops.example.com")).isEqualTo(404);
    }
}
