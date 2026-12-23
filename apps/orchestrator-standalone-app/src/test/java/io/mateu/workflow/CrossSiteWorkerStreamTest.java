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

/**
 * The worker task stream through the app's real filter chain: opening it leases tasks, so a browser's request is
 * refused unless it is provably same-origin or from a trusted origin — over plain HTTP too, where browsers send no
 * fetch metadata and an image's GET no Origin — and HEAD opens nothing. Worker clients are not affected.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "eventconductor.security.enabled=true",
        "eventconductor.security.password=admin-password",
        "eventconductor.security.trusted-origins=https://ops.example.com",
        "workflow.workers.http.enabled=true",
        "workflow.workers.http.topics=payments",
        "workflow.workers.http.api-keys.billing=billing-worker-key",
})
class CrossSiteWorkerStreamTest {

    static final String CHROME = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131 Safari/537.36";
    static final String BASIC = "Basic " + Base64.getEncoder().encodeToString("admin:admin-password".getBytes(StandardCharsets.UTF_8));

    @LocalServerPort int port;
    final HttpClient http = HttpClient.newHttpClient();

    /** The status, read as soon as the headers arrive (a stream that opened stays open). */
    int open(String method, String... headers) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port
                + "/workflow/api/workers/stream?workerId=w1&topics=payments"))
                .method(method, HttpRequest.BodyPublishers.noBody());
        for (int i = 0; i < headers.length; i += 2) request.header(headers[i], headers[i + 1]);
        var response = http.sendAsync(request.build(), HttpResponse.BodyHandlers.ofInputStream()).get(20, TimeUnit.SECONDS);
        response.body().close();
        return response.statusCode();
    }

    @Test
    void aBrowsersRequestIsRefusedUnlessProvablySameOriginOrTrusted() throws Exception {
        // an <img> over plain HTTP: no Sec-Fetch-Site, no Origin, the browser's User-Agent and the operator's Basic credentials
        assertThat(open("GET", "User-Agent", CHROME, "Authorization", BASIC, "Accept", "image/avif,*/*;q=0.8")).isEqualTo(403);
        assertThat(open("GET", "User-Agent", CHROME, "Authorization", BASIC, "Sec-Fetch-Site", "cross-site")).isEqualTo(403);
        assertThat(open("GET", "User-Agent", CHROME, "Authorization", BASIC, "Sec-Fetch-Site", "same-origin")).isEqualTo(200);
        assertThat(open("GET", "User-Agent", CHROME, "Authorization", BASIC, "Origin", "https://ops.example.com")).isEqualTo(200);
    }

    @Test
    void workerClientsStillOpenIt() throws Exception {
        assertThat(open("GET", "X-Api-Key", "billing-worker-key", "Accept", "text/event-stream")).isEqualTo(200);
        assertThat(open("GET", "User-Agent", "python-requests/2.32.3", "X-Api-Key", "billing-worker-key")).isEqualTo(200);
        assertThat(open("GET", "Authorization", BASIC, "Accept", "text/event-stream")).isEqualTo(200);
    }

    @Test
    void headOpensNothing() throws Exception {
        assertThat(open("HEAD", "X-Api-Key", "billing-worker-key")).isEqualTo(405);
        assertThat(open("HEAD", "User-Agent", CHROME, "Authorization", BASIC, "Sec-Fetch-Site", "cross-site")).isEqualTo(403);
    }
}
