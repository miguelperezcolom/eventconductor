package io.mateu.workflow.integration.credentials;

import com.sun.net.httpserver.HttpServer;
import io.mateu.workflow.worker.api.credentials.CredentialUnavailableException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CredentialServiceTest {

    private final InMemoryCredentialRepository repository = new InMemoryCredentialRepository();
    private final AtomicReference<List<String>> usedBy = new AtomicReference<>(List.of());
    private final CredentialService service = new CredentialService(repository,
            new CredentialCipher(MasterKeyCredentialKeyProvider.of(CredentialCipherTest.KEY_B)), name -> usedBy.get(),
            HttpClient.newHttpClient(), Clock.systemUTC());
    private HttpServer server;

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    @Test
    void createListAndAccessWithoutEverReturningASecret() {
        var created = service.create(new CredentialService.NewCredential("slack-acme", "bearer", "Slack bot",
                List.of("slack.com", "*.slack.com"), null, Map.of("token", "xoxb-1")), "ana");
        assertThat(created.toString()).doesNotContain("xoxb-1");
        assertThat(service.list()).extracting(Credential::name).containsExactly("slack-acme");
        var access = service.access("slack-acme");
        assertThat(access.type()).isEqualTo("bearer");
        assertThat(access.token()).isEqualTo("xoxb-1");
        assertThat(access.hosts()).containsExactly("slack.com", "*.slack.com");
        assertThat(access.toString()).doesNotContain("xoxb-1");
        assertThat(service.get("slack-acme").lastUsedAt()).isNotNull();
        assertThat(service.audit("slack-acme", 10)).extracting(CredentialAuditEntry::action).containsExactly("created");
        assertThat(service.audit("slack-acme", 10).toString()).doesNotContain("xoxb-1");
    }

    @Test
    void validation() {
        assertThatThrownBy(() -> service.create(new CredentialService.NewCredential("x", "bearer", null, List.of(),
                null, Map.of("token", "t")), "ana")).hasMessageContaining("must list the hosts");
        assertThatThrownBy(() -> service.create(new CredentialService.NewCredential("x", "bearer", null, List.of("*"),
                null, Map.of("token", "t")), "ana")).hasMessageContaining("not a host name");
        assertThatThrownBy(() -> service.create(new CredentialService.NewCredential("x y", "bearer", null, List.of("a.com"),
                null, Map.of("token", "t")), "ana")).hasMessageContaining("name");
        assertThatThrownBy(() -> service.create(new CredentialService.NewCredential("x", "magic", null, List.of("a.com"),
                null, Map.of()), "ana")).hasMessageContaining("unknown credential type");
        assertThatThrownBy(() -> service.create(new CredentialService.NewCredential("x", "basic", null, List.of("a.com"),
                null, Map.of("username", "u")), "ana")).hasMessageContaining("needs [password]");
        assertThatThrownBy(() -> service.create(new CredentialService.NewCredential("x", "api-key", null, List.of("a.com"),
                Map.of("value", "v"), Map.of("value", "v")), "ana")).hasMessageContaining("it is a secret");
        assertThatThrownBy(() -> service.create(new CredentialService.NewCredential("x", "oauth2-client-credentials", null,
                List.of("a.com"), Map.of("tokenUri", "http://idp.example.com/token"), Map.of("clientId", "c", "clientSecret", "s")), "ana"))
                .hasMessageContaining("https");
        service.create(new CredentialService.NewCredential("x", "bearer", null, List.of("a.com"), null, Map.of("token", "t")), "ana");
        assertThatThrownBy(() -> service.create(new CredentialService.NewCredential("x", "bearer", null, List.of("a.com"),
                null, Map.of("token", "t")), "ana")).isInstanceOf(CredentialException.Conflict.class);
    }

    @Test
    void apiKeyAndBasicMaterial() {
        service.create(new CredentialService.NewCredential("jira", "api-key", null, List.of("acme.atlassian.net"),
                Map.of("header", "X-Jira-Key", "in", "header"), Map.of("value", "k-1")), "ana");
        var key = service.access("jira");
        assertThat(key.header()).isEqualTo("X-Jira-Key");
        assertThat(key.value()).isEqualTo("k-1");
        service.create(new CredentialService.NewCredential("legacy", "basic", null, List.of("legacy.acme.com"),
                null, Map.of("username", "u", "password", "p")), "ana");
        assertThat(service.access("legacy").password()).isEqualTo("p");
    }

    @Test
    void rotateDisableEnableAndDelete() {
        service.create(new CredentialService.NewCredential("gh", "bearer", null, List.of("api.github.com"), null,
                Map.of("token", "old")), "ana");
        service.rotate("gh", Map.of("token", "new"), "bo");
        assertThat(service.access("gh").token()).isEqualTo("new");
        service.disable("gh", "leaked", "bo");
        assertThatThrownBy(() -> service.access("gh")).isInstanceOf(CredentialUnavailableException.class)
                .hasMessageContaining("disabled (leaked)")
                .satisfies(e -> assertThat(((CredentialUnavailableException) e).retryable()).isFalse());
        service.enable("gh", "bo");
        assertThat(service.access("gh").token()).isEqualTo("new");

        usedBy.set(List.of("deploy-flow"));
        assertThatThrownBy(() -> service.delete("gh", "bo")).isInstanceOf(CredentialException.Conflict.class)
                .hasMessageContaining("deploy-flow");
        usedBy.set(List.of());
        service.delete("gh", "bo");
        assertThatThrownBy(() -> service.access("gh")).isInstanceOf(CredentialUnavailableException.class)
                .hasMessageContaining("does not exist");
        assertThat(repository.auditOf("gh", 20)).extracting(CredentialAuditEntry::action)
                .contains("created", "rotated", "disabled", "use-denied", "enabled", "delete-refused", "deleted");
    }

    @Test
    void withoutAMasterKeyTheStoreIsDisabled() {
        var disabled = new CredentialService(repository, null, null, HttpClient.newHttpClient(), Clock.systemUTC());
        assertThat(disabled.enabled()).isFalse();
        assertThatThrownBy(() -> disabled.create(new CredentialService.NewCredential("x", "bearer", null,
                List.of("a.com"), null, Map.of("token", "t")), "ana")).isInstanceOf(CredentialException.StoreDisabled.class);
        assertThatThrownBy(() -> disabled.access("x")).isInstanceOf(CredentialUnavailableException.class)
                .hasMessageContaining("disabled");
    }

    @Test
    void clientCredentialsTokensAreFetchedOnceAndARefusalNeedsAPerson() throws Exception {
        var calls = new AtomicInteger();
        var refuse = new java.util.concurrent.atomic.AtomicBoolean();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> {
            calls.incrementAndGet();
            var auth = exchange.getRequestHeaders().getFirst("Authorization");
            var ok = !refuse.get() && auth != null && auth.equals("Basic " + java.util.Base64.getEncoder()
                    .encodeToString("ec:s3cret".getBytes(StandardCharsets.UTF_8)));
            var body = ok ? "{\"access_token\":\"at-" + calls.get() + "\",\"expires_in\":3600}" : "{\"error\":\"invalid_client\"}";
            exchange.sendResponseHeaders(ok ? 200 : 401, body.length());
            exchange.getResponseBody().write(body.getBytes(StandardCharsets.UTF_8));
            exchange.close();
        });
        server.start();
        var tokenUri = "http://127.0.0.1:" + server.getAddress().getPort() + "/token";
        service.create(new CredentialService.NewCredential("graph", "oauth2-client-credentials", null,
                List.of("graph.microsoft.com"), Map.of("tokenUri", tokenUri, "scope", "https://graph.microsoft.com/.default"),
                Map.of("clientId", "ec", "clientSecret", "s3cret")), "ana");

        var first = service.access("graph");
        assertThat(first.type()).isEqualTo("bearer");
        assertThat(first.token()).isEqualTo("at-1");
        assertThat(first.expiresAt()).isNotNull();
        assertThat(first.toString()).doesNotContain("s3cret");
        assertThat(service.access("graph").token()).isEqualTo("at-1");
        assertThat(calls).hasValue(1);

        service.rotate("graph", Map.of("clientId", "ec", "clientSecret", "s3cret"), "ana");
        refuse.set(true);
        assertThatThrownBy(() -> service.access("graph")).isInstanceOf(CredentialUnavailableException.class)
                .hasMessageContaining("401");
        assertThat(service.get("graph").status()).isEqualTo(CredentialStatus.NEEDS_REAUTH);
        refuse.set(false);
        service.rotate("graph", Map.of("clientId", "ec", "clientSecret", "s3cret"), "ana");
        assertThat(service.get("graph").status()).isEqualTo(CredentialStatus.ACTIVE);
        assertThat(service.access("graph").token()).startsWith("at-");
    }
}
