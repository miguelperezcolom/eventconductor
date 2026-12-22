package io.mateu.workflow;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

/**
 * With {@code SECURITY_ENABLED=false} the app needs no credentials, so any page in a browser that reaches it could
 * post to it: requests a browser sends for another site are refused there too, and everything else still passes.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "eventconductor.security.enabled=false",
})
class CrossSiteRequestOpenAppTest {

    @LocalServerPort int port;
    final HttpClient http = HttpClient.newHttpClient();

    int post(String... headers) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port
                        + "/workflow/api/processes/no-such-process/cancel"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("x=1"));
        for (int i = 0; i < headers.length; i += 2) {
            request.header(headers[i], headers[i + 1]);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    @Test
    void aCrossSitePostIsRefusedEvenWithSecurityOff() throws Exception {
        assertThat(post("Sec-Fetch-Site", "cross-site", "Origin", "https://evil.example")).isEqualTo(403);
        assertThat(post("Origin", "https://evil.example")).isEqualTo(403);
    }

    @Test
    void machineClientsStillReachIt() throws Exception {
        assertThat(post()).isEqualTo(404);
        assertThat(post("Sec-Fetch-Site", "same-origin")).isEqualTo(404);
    }
}
