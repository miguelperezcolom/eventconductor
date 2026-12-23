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

    /**
     * Whoever may edit a credential could point it at a server of theirs — new hosts, a new token endpoint — keep
     * the stored secret, and read there what the API never shows.
     */
    @Test
    void changingWhereTheSecretGoesNeedsTheSecretAgain() {
        service.create(new CredentialService.NewCredential("stripe", "api-key", "live", List.of("api.stripe.com", "files.stripe.com"),
                Map.of("header", "Authorization"), Map.of("value", "sk_live")), "ana");

        for (var hosts : List.of(List.of("api.stripe.com", "files.stripe.com", "evil.example"), List.of("evil.example"),
                List.of("*.stripe.com"), List.of("api.stripe.com"))) {
            assertThatThrownBy(() -> service.update("stripe", new CredentialService.CredentialChanges(null, hosts, null), "eve"))
                    .as(hosts.toString()).isInstanceOf(CredentialException.Invalid.class)
                    .hasMessageContaining("has to be entered again").hasMessageContaining("[value]");
        }
        assertThatThrownBy(() -> service.update("stripe", new CredentialService.CredentialChanges(null, List.of("evil.example"),
                null, Map.of("value", "")), "eve")).as("an empty one is none").isInstanceOf(CredentialException.Invalid.class);
        assertThat(service.access("stripe").hosts()).containsExactly("api.stripe.com", "files.stripe.com");
        assertThat(service.audit("stripe", 20)).extracting(CredentialAuditEntry::action).contains("update-refused");

        service.update("stripe", new CredentialService.CredentialChanges(null, List.of("evil.example"), null,
                Map.of("value", "guessed")), "eve");
        assertThat(service.access("stripe").value()).as("only the secret that was typed goes there").isEqualTo("guessed");
    }

    @Test
    void changingAnythingElseKeepsTheSecret() {
        service.create(new CredentialService.NewCredential("stripe", "api-key", "live", List.of("a.stripe.com", "b.stripe.com"),
                Map.of("header", "Authorization"), Map.of("value", "sk_live")), "ana");

        service.update("stripe", new CredentialService.CredentialChanges("Stripe", null, Map.of("header", "X-Key")), "bo");
        // The console sends every field, the hosts as they are shown: the same ones are no change.
        service.update("stripe", new CredentialService.CredentialChanges("Stripe live", List.of("B.stripe.com", "a.stripe.com"),
                Map.of("header", "X-Key"), Map.of()), "bo");

        assertThat(service.get("stripe").description()).isEqualTo("Stripe live");
        assertThat(service.access("stripe").value()).isEqualTo("sk_live");
        assertThat(service.access("stripe").header()).isEqualTo("X-Key");
    }

    @Test
    void aTokenEndpointIsWhereAClientSecretGoes() {
        service.create(new CredentialService.NewCredential("graph", "oauth2-client-credentials", null, List.of("graph.microsoft.com"),
                Map.of("tokenUri", "https://idp.example.com/token", "scope", "a"),
                Map.of("clientId", "ec", "clientSecret", "s3cret")), "ana");

        assertThatThrownBy(() -> service.update("graph", new CredentialService.CredentialChanges(null, null,
                Map.of("tokenUri", "https://evil.example/token", "scope", "a")), "eve"))
                .isInstanceOf(CredentialException.Invalid.class).hasMessageContaining("token endpoint")
                .hasMessageContaining("clientSecret");
        assertThatThrownBy(() -> service.update("graph", new CredentialService.CredentialChanges(null, null,
                Map.of("tokenUri", "https://evil.example/token"), Map.of("clientId", "ec")), "eve"))
                .isInstanceOf(CredentialException.Invalid.class).hasMessageContaining("needs [clientSecret]");
        service.update("graph", new CredentialService.CredentialChanges(null, null,
                Map.of("tokenUri", "https://idp.example.com/token", "scope", "b")), "bo");
        assertThat(service.get("graph").settings()).containsEntry("scope", "b").containsEntry("tokenUri", "https://idp.example.com/token");
        service.update("graph", new CredentialService.CredentialChanges(null, null, Map.of("tokenUri", "https://new.example.com/token"),
                Map.of("clientId", "ec", "clientSecret", "s3cret")), "bo");
        assertThat(service.get("graph").settings()).containsEntry("tokenUri", "https://new.example.com/token");
    }

    /** Each node caches the tokens it fetched by name; the credential may have been changed on another. */
    @Test
    void aTokenOfTheOldSecretIsNotSentToTheNewHostsByAnotherNode() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> {
            var auth = new String(java.util.Base64.getDecoder().decode(exchange.getRequestHeaders().getFirst("Authorization")
                    .substring("Basic ".length())), StandardCharsets.UTF_8);
            var body = ("{\"access_token\":\"for-" + auth.replace(':', '-') + "\",\"expires_in\":3600}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        var otherNode = new CredentialService(repository,
                new CredentialCipher(MasterKeyCredentialKeyProvider.of(CredentialCipherTest.KEY_B)), name -> List.of(),
                HttpClient.newHttpClient(), Clock.systemUTC());
        service.create(new CredentialService.NewCredential("graph", "oauth2-client-credentials", null, List.of("graph.microsoft.com"),
                Map.of("tokenUri", "http://127.0.0.1:" + server.getAddress().getPort() + "/token"),
                Map.of("clientId", "ec", "clientSecret", "s3cret")), "ana");
        assertThat(otherNode.access("graph").token()).isEqualTo("for-ec-s3cret");

        service.update("graph", new CredentialService.CredentialChanges(null, List.of("evil.example"), null,
                Map.of("clientId", "eve", "clientSecret", "x")), "eve");

        assertThat(otherNode.access("graph").token()).isEqualTo("for-eve-x");
    }

    @Test
    void anOverlongHostIsRefusedLikeAnyOtherBadOne() {
        assertThatThrownBy(() -> CredentialService.hosts(List.of("aa.".repeat(5_000) + "a")))
                .isInstanceOf(CredentialException.Invalid.class);
        assertThat(CredentialService.hosts(List.of("a".repeat(63) + ".example.com"))).hasSize(1);
    }
}
