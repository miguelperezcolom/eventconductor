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

/** Trusted origins written as a YAML list (indexed properties) bind as well as a comma-separated value. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "eventconductor.security.enabled=true",
        "eventconductor.security.password=admin-password",
        "eventconductor.security.trusted-origins[0]=https://ops.example.com",
        "eventconductor.security.trusted-origins[1]=http://ops_portal:3000",
})
class CrossSiteTrustedOriginsListTest {

    @LocalServerPort int port;
    final HttpClient http = HttpClient.newHttpClient();

    int post(String origin) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port
                        + "/workflow/api/processes/no-such-process/cancel"))
                .header("Authorization", "Basic " + Base64.getEncoder()
                        .encodeToString("admin:admin-password".getBytes(StandardCharsets.UTF_8)))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Sec-Fetch-Site", "cross-site").header("Origin", origin)
                .POST(HttpRequest.BodyPublishers.ofString("x=1"));
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    @Test
    void eachListedOriginIsTrusted() throws Exception {
        assertThat(post("https://ops.example.com")).isEqualTo(404);
        assertThat(post("http://ops_portal:3000")).isEqualTo(404);
        assertThat(post("https://evil.example")).isEqualTo(403);
    }
}
