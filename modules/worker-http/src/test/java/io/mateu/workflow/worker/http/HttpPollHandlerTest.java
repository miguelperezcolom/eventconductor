package io.mateu.workflow.worker.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.mateu.workflow.worker.api.TaskFailure;
import io.mateu.workflow.worker.api.credentials.CredentialAccess;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HttpPollHandlerTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    HttpServer server;
    String base;
    final AtomicReference<String> body = new AtomicReference<>("[]");
    final List<String> uris = new CopyOnWriteArrayList<>();
    final List<String> authorizations = new CopyOnWriteArrayList<>();
    HttpWorkerProperties properties;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            uris.add(exchange.getRequestURI().toString());
            authorizations.add(String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
            var bytes = body.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.getResponseHeaders().add("X-Next", "page-2");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        properties = new HttpWorkerProperties();
        var connection = new HttpWorkerProperties.Connection();
        connection.setBaseUrl(base + "/sheets");
        properties.getConnections().put("sheets", connection);
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private HttpPollHandler handler(List<String> allowedHosts) {
        var store = Map.of("sheets-acme", CredentialAccess.bearer("sheets-acme", "sk-poll-secret", List.of("127.0.0.1"), null),
                "elsewhere", CredentialAccess.bearer("elsewhere", "other", List.of("api.example.com"), null));
        return new HttpPollHandler(new HttpCallHandler(properties, new SecretResolver(name -> null),
                new HostGuard(allowedHosts, InetAddress::getAllByName), null, () -> store::get));
    }

    private Map<String, Object> result(Map<String, Object> output) throws IOException {
        @SuppressWarnings("unchecked")
        var parsed = (Map<String, Object>) JSON.readValue((String) output.get(HttpPollHandler.RESULT_VARIABLE), Map.class);
        return parsed;
    }

    private Map<String, Object> poll(String json) throws Exception {
        return result(handler(List.of()).handle(new HttpPollHandler.Input(JSON.readTree(json)), null));
    }

    @Test
    @SuppressWarnings("unchecked")
    void readsTheItemsTheirIdsAndTheNextCursorThroughAConnectionWithAStoredCredential() throws Exception {
        body.set("""
                {"values":[["B-1","Ana","2026-12-01"],["B-2","Bo","2026-12-03"],["B-1","Ana","2026-12-01"]]}""");

        var result = poll("""
                {"request":{"method":"GET","connection":"sheets","path":"/rows","query":{"since":"2026-11-30"},
                            "auth":{"credential":"sheets-acme"}},
                 "items":"body.values","itemId":"${item[0]}","cursor":"${max(map(items, i -> i[2]))}",
                 "previousCursor":"2026-11-30","maxItems":50}""");

        assertThat(uris).containsExactly("/sheets/rows?since=2026-11-30");
        assertThat(authorizations).containsExactly("Bearer sk-poll-secret");
        var items = (List<Map<String, Object>>) result.get("items");
        assertThat(items).extracting(i -> i.get("id")).containsExactly("B-1", "B-2");
        assertThat(items.getFirst().get("data")).isEqualTo(List.of("B-1", "Ana", "2026-12-01"));
        assertThat(result).containsEntry("cursor", "2026-12-03").containsEntry("found", 3)
                .containsEntry("truncated", false).containsEntry("status", 200);
        assertThat(result.toString()).doesNotContain("sk-poll-secret");
    }

    @Test
    @SuppressWarnings("unchecked")
    void aBodyThatIsAListIsTheItemsByDefaultAndMaxItemsBoundsWhatIsKept() throws Exception {
        body.set("[{\"id\":1,\"at\":10},{\"id\":2,\"at\":20},{\"id\":3,\"at\":30}]");

        var result = poll("""
                {"request":{"connection":"sheets","path":"/issues"},"itemId":"${item.id}","cursor":"${max(map(items, i -> i.at))}","maxItems":2}""");

        assertThat((List<Map<String, Object>>) result.get("items")).extracting(i -> i.get("id")).containsExactly("1", "2");
        assertThat(result).containsEntry("truncated", true).containsEntry("cursor", "20");
    }

    @Test
    void aCursorKeepsItsValueWhenNothingIsNewAndMayComeFromTheHeaders() throws Exception {
        body.set("[]");
        var unchanged = poll("""
                {"request":{"connection":"sheets","path":"/issues"},"itemId":"${item.id}","cursor":"${max(map(items, i -> i.at))}",
                 "previousCursor":"42"}""");
        assertThat(unchanged).containsEntry("cursor", "42").containsEntry("found", 0);

        var fromHeader = poll("""
                {"request":{"connection":"sheets","path":"/issues"},"itemId":"${item.id}","cursor":"${headers['x-next']}"}""");
        assertThat(fromHeader).containsEntry("cursor", "page-2");
    }

    @Test
    void itemsThatAreNotAListOrAnItemWithoutAnIdFailThePoll() {
        body.set("{\"values\":{\"a\":1}}");
        assertThatThrownBy(() -> poll("""
                {"request":{"connection":"sheets","path":"/x"},"items":"body.values","itemId":"${item.id}"}"""))
                .isInstanceOf(TaskFailure.class).hasMessageContaining("an object")
                .extracting("code").isEqualTo("POLL_ITEMS");

        body.set("[{\"name\":\"no id\"}]");
        assertThatThrownBy(() -> poll("""
                {"request":{"connection":"sheets","path":"/x"},"itemId":"${item.id}"}"""))
                .isInstanceOf(TaskFailure.class).extracting("code").isEqualTo("POLL_ITEM_ID");

        assertThatThrownBy(() -> poll("{\"request\":{\"connection\":\"sheets\",\"path\":\"/x\"}}"))
                .isInstanceOf(TaskFailure.class).extracting("code").isEqualTo("POLL_ITEM_ID");
        assertThatThrownBy(() -> poll("{}"))
                .isInstanceOf(TaskFailure.class).extracting("code").isEqualTo("HTTP_REQUEST");
    }

    @Test
    void aPollGoesThroughTheSameGuardsAsAnHttpCall() throws Exception {
        // The host allowlist: a loopback URL is refused when only api.example.com may be reached.
        JsonNode outside = JSON.readTree("""
                {"request":{"url":"%s/x"},"itemId":"${item.id}"}""".formatted(base));
        assertThatThrownBy(() -> handler(List.of("api.example.com")).handle(new HttpPollHandler.Input(outside), null))
                .isInstanceOf(TaskFailure.class).extracting("code").isEqualTo("HTTP_FORBIDDEN_HOST");

        // A stored credential goes only to the hosts it is bound to.
        assertThatThrownBy(() -> poll("""
                {"request":{"connection":"sheets","path":"/rows","auth":{"credential":"elsewhere"}},"itemId":"${item.id}"}"""))
                .isInstanceOf(TaskFailure.class).extracting("code").isEqualTo("HTTP_FORBIDDEN_AUTH");
        assertThat(uris).isEmpty();
    }

    @Test
    void theAutoConfigurationRegistersHttpPollBesideHttpCall() {
        var configuration = new HttpWorkerAutoConfiguration();
        var registration = configuration.httpPollTaskRegistration(handler(List.of()), properties);
        assertThat(registration.ref()).isEqualTo("http-poll@1");
        assertThat(registration.topic()).isEqualTo(properties.getTopic());
    }
}
