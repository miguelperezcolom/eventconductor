package io.mateu.workflow;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

/** Under a context path and a prefix-mapped dispatcher the rules still find the engine's paths and the task stream. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "eventconductor.security.enabled=true",
        "eventconductor.security.password=admin-password",
        "server.servlet.context-path=/ctx",
        "spring.mvc.servlet.path=/api",
        "workflow.workers.http.enabled=true",
        "workflow.workers.http.topics=payments",
        "workflow.workers.http.api-keys.billing=billing-worker-key",
})
class CrossSiteMappedPathsTest {

    static final String BASIC = "Basic " + Base64.getEncoder().encodeToString("admin:admin-password".getBytes(StandardCharsets.UTF_8));

    @LocalServerPort int port;
    final HttpClient http = HttpClient.newHttpClient();

    int send(String method, String path, String... headers) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/ctx/api" + path))
                .method(method, method.equals("POST") ? HttpRequest.BodyPublishers.ofString("x=1") : HttpRequest.BodyPublishers.noBody())
                .header("Authorization", BASIC);
        for (int i = 0; i < headers.length; i += 2) request.header(headers[i], headers[i + 1]);
        var response = http.sendAsync(request.build(), HttpResponse.BodyHandlers.ofInputStream()).get(20, TimeUnit.SECONDS);
        response.body().close();
        return response.statusCode();
    }

    @Test
    void theRulesApplyUnderTheMappedPaths() throws Exception {
        assertThat(send("POST", "/workflow/api/processes/no-such-process/cancel",
                "Content-Type", "application/x-www-form-urlencoded", "Sec-Fetch-Site", "cross-site")).isEqualTo(403);
        assertThat(send("POST", "/workflow/api/processes/no-such-process/cancel",
                "Content-Type", "application/x-www-form-urlencoded")).isEqualTo(404);
        assertThat(send("GET", "/workflow/api/workers/stream?workerId=w&topics=payments",
                "User-Agent", "Mozilla/5.0 (X11; Linux x86_64) Chrome/131")).isEqualTo(403);
        assertThat(send("GET", "/workflow/api/workers/stream?workerId=w&topics=payments",
                "Accept", "text/event-stream")).isEqualTo(200);
    }
}
