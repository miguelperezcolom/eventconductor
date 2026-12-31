package io.mateu.workflow;

import com.sun.net.httpserver.HttpServer;
import io.mateu.modux.permissions.gateway.InternalTokens;
import io.mateu.modux.permissions.gateway.SigningKeys;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Tokens written by the class that the gateway of Modux Access uses, through the app's real filter chains. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "eventconductor.security.enabled=true",
        "eventconductor.security.password=admin-password",
        "workflow.modux-access.installation=bookings",
        "workflow.modux-access.issuer=gateway",
        "workflow.deployment.enabled=true",
        "workflow.deployment.required-roles=eventconductor-deployer",
})
class ModuxAccessTest {

    static final List<String> BITS = List.of("view", "start", "cancel", "pause", "resume", "retry", "restart");
    static final SigningKeys KEYS = SigningKeys.ephemeral();
    static HttpServer keys;

    @DynamicPropertySource
    static void gateway(DynamicPropertyRegistry registry) throws Exception {
        keys = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        var body = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsBytes(KEYS.jwks());
        keys.createContext("/", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (var out = exchange.getResponseBody()) { out.write(body); }
        });
        keys.start();
        registry.add("workflow.modux-access.jwk-set-uri", () -> "http://127.0.0.1:" + keys.getAddress().getPort() + "/");
    }

    @AfterAll
    static void stop() { keys.stop(0); }

    @LocalServerPort int port;
    final HttpClient http = HttpClient.newHttpClient();

    static String token(SigningKeys signedWith, String issuer, String audience, String scope, String... granted) {
        int bits = 0;
        for (var name : granted) bits |= 1 << BITS.indexOf(name);
        var value = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[] {(byte) bits});
        return "Bearer " + new InternalTokens(signedWith, issuer, Duration.ofMinutes(1), 6144)
                .issue("ana", "Ana", audience, List.of(), Map.of("processes", Map.of("v", 1, scope, value)), null);
    }

    static String here(String... granted) { return token(KEYS, "gateway", "eventconductor", "ec:bookings", granted); }

    int send(String method, String path, String authorization) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).header("Content-Type", "application/json")
                .method(method, method.equals("GET") ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString("{}"));
        if (authorization != null) request.header("Authorization", authorization);
        return http.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    @ParameterizedTest
    @CsvSource({"GET,/none,view", "GET,/none/steps,view", "GET,/none/logs,view", "POST,/none/cancel,cancel", "POST,/none/pause,pause",
            "POST,/none/resume,resume", "POST,/none/retry,retry", "POST,/none/restart,restart"})
    void eachRequestNeedsItsOwnPermission(String method, String path, String permission) throws Exception {
        var others = BITS.stream().filter(p -> !p.equals(permission)).toArray(String[]::new);
        var url = "/workflow/api/processes" + path;
        assertThat(send(method, url, here(permission))).as("allowed: the process does not exist").isEqualTo(404);
        assertThat(send(method, url, here(others))).as("all the others").isEqualTo(403);
    }

    @Test
    void listingAndStartingToo() throws Exception {
        assertThat(send("GET", "/workflow/api/processes", here("view"))).isEqualTo(200);
        assertThat(send("GET", "/workflow/api/processes", here("start"))).isEqualTo(403);
        assertThat(send("POST", "/workflow/api/processes", here("view"))).isEqualTo(403);
        assertThat(send("POST", "/workflow/api/processes", here("start"))).as("past the chain: an empty request").isBetween(400, 499).isNotIn(401, 403);
    }

    @Test
    void aGrantForAnotherInstallationIsWorthNothingHereAndOneForAllIs() throws Exception {
        assertThat(send("GET", "/workflow/api/processes", token(KEYS, "gateway", "eventconductor", "ec:billing", "view"))).isEqualTo(403);
        assertThat(send("GET", "/workflow/api/processes", token(KEYS, "gateway", "eventconductor", "*", "view"))).isEqualTo(200);
    }

    @ParameterizedTest
    @CsvSource({"GET,/", "GET,/actuator/metrics", "GET,/workflow/api/processes/none/variables", "GET,/workflow/api/schedules",
            "GET,/workflow/api/credentials", "PUT,/workflow/api/definitions/x", "DELETE,/workflow/api/definitions/x",
            "POST,/workflow/api/batch-operations", "POST,/workflow/api/processes/none/migrate", "POST,/workflow/api/processes/none/variables",
            "POST,/workflow/api/%70rocesses/none/migrate"})
    void nothingElseOpens(String method, String path) throws Exception {
        assertThat(send(method, path, here(BITS.toArray(String[]::new)))).isIn(400, 403);
    }

    @Test
    void aTokenThatIsNotOfTheGatewayOrNotForHereIsRefused() throws Exception {
        assertThat(send("GET", "/workflow/api/processes", token(SigningKeys.ephemeral(), "gateway", "eventconductor", "*", "view"))).isEqualTo(401);
        assertThat(send("GET", "/workflow/api/processes", token(KEYS, "gateway", "sales", "*", "view"))).isEqualTo(401);
        assertThat(send("GET", "/workflow/api/processes", token(KEYS, "another", "eventconductor", "*", "view"))).isEqualTo(401);
    }

    @Test
    void theUsersOfTheAppGoOnAsBefore() throws Exception {
        var admin = "Basic " + Base64.getEncoder().encodeToString("admin:admin-password".getBytes());
        assertThat(send("GET", "/workflow/api/processes", admin)).isEqualTo(200);
        assertThat(send("GET", "/workflow/api/schedules", admin)).isEqualTo(200);
        assertThat(send("GET", "/workflow/api/processes", null)).isEqualTo(401);
    }

    @Test
    void itDoesNotStartWithSecurityOff() {
        var environment = new MockEnvironment().withProperty("workflow.modux-access.installation", "bookings")
                .withProperty("eventconductor.security.enabled", "false");
        assertThatThrownBy(() -> new ModuxAccessConfig().moduxAccessChain(null, environment))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("eventconductor.security.enabled");
    }
}
