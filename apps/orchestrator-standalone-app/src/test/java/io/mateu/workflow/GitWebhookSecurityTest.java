package io.mateu.workflow;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The git-import webhook through the standalone app's real filter chain, with a webhook secret set: a git provider
 * gets past HTTP Basic without credentials, and the endpoint's own signature check is what lets it in or not.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "eventconductor.security.enabled=true",
        "eventconductor.security.password=admin-password",
        "workflow.git-import.webhook-secret=webhook-secret",
})
class GitWebhookSecurityTest {

    static final String PREFIX = "/workflow/webhooks/";
    static final String BODY = "{\"ref\":\"refs/heads/main\",\"repository\":{\"clone_url\":\"https://git.example/defs.git\"}}";

    @LocalServerPort int port;
    final HttpClient http = HttpClient.newHttpClient();

    HttpResponse<String> post(String path, String... headers) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(BODY));
        for (int i = 0; i < headers.length; i += 2) request.header(headers[i], headers[i + 1]);
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    static String signature(String secret) throws Exception {
        var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return "sha256=" + HexFormat.of().formatHex(mac.doFinal(BODY.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void aSignedDeliveryGetsInWithoutBasicCredentials() throws Exception {
        assertThat(post(PREFIX + "github", "X-Hub-Signature-256", signature("webhook-secret")).statusCode()).isEqualTo(202);
        assertThat(post(PREFIX + "generic", "X-Webhook-Token", "webhook-secret").statusCode()).isEqualTo(202);
    }

    @Test
    void anUnsignedOrWronglySignedDeliveryIsRefusedByTheEndpointItself() throws Exception {
        for (var response : java.util.List.of(
                post(PREFIX + "github"),
                post(PREFIX + "github", "X-Hub-Signature-256", signature("another-secret")),
                post(PREFIX + "generic", "X-Webhook-Token", "another-secret"))) {
            // The endpoint's refusal (its error page, rendered behind the chain, carries the Basic challenge).
            assertThat(response.statusCode()).isEqualTo(401);
        }
    }

    @Test
    void onlyTheWebhookIsLetPast() throws Exception {
        // Anything else, or the webhook path with more segments, still needs credentials.
        for (var path : new String[] {PREFIX + "github/x", PREFIX, "/actuator/env"}) {
            var response = post(path, "X-Hub-Signature-256", signature("webhook-secret"));
            assertThat(response.statusCode()).as(path).isEqualTo(401);
            assertThat(response.headers().firstValue("WWW-Authenticate")).as(path)
                    .hasValueSatisfying(value -> assertThat(value).startsWith("Basic"));
        }
    }

    @Test
    void aBrowserPostingForAnotherSiteIsStillRefused() throws Exception {
        assertThat(post(PREFIX + "github", "X-Hub-Signature-256", signature("webhook-secret"),
                "Sec-Fetch-Site", "cross-site", "Origin", "https://evil.example").statusCode()).isEqualTo(403);
    }
}
