package io.mateu.workflow.integration.credentials;

import io.mateu.workflow.schema.ManagedSchema;
import io.mateu.workflow.schema.ManagedSchemaInitializer;
import io.mateu.workflow.worker.api.credentials.CredentialUnavailableException;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * OAuth2 against the shipped migrations (V1 + V2): apps and pending flows stored, a state taken once, and two
 * engine nodes sharing one database refreshing an expired token exactly once (the row lock).
 */
class JdbcOAuth2Test {

    FakeOAuth2Provider provider;
    javax.sql.DataSource dataSource;
    MutableClock clock = new MutableClock();

    @BeforeEach
    void setUp() throws Exception {
        provider = new FakeOAuth2Provider();
        dataSource = newDatabase();
        new ManagedSchemaInitializer(new ManagedSchema("credentials", CredentialsAutoConfiguration.LOCATION,
                CredentialsAutoConfiguration.HISTORY_TABLE), dataSource).afterPropertiesSet();
    }

    /** An empty database; H2 here, a real one in the subclasses. */
    javax.sql.DataSource newDatabase() {
        var h2 = new JdbcDataSource();
        h2.setURL("jdbc:h2:mem:oauth2-" + System.nanoTime() + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=20000");
        return h2;
    }

    @AfterEach
    void stop() {
        provider.close();
    }

    /** One engine node: its own services over the shared database. */
    record Node(CredentialService credentials, OAuth2Service oauth2) {
    }

    private Node newNode() {
        var jdbc = new JdbcTemplate(dataSource);
        var credentials = new CredentialService(new JdbcCredentialRepository(jdbc),
                new CredentialCipher(MasterKeyCredentialKeyProvider.of(CredentialCipherTest.KEY_B)), name -> List.of(),
                HttpClient.newHttpClient(), clock);
        var properties = new CredentialsProperties.OAuth2();
        properties.setRedirectUri(OAuth2ServiceTest.REDIRECT);
        return new Node(credentials, new OAuth2Service(credentials, new JdbcOAuth2Repository(jdbc), HttpClient.newHttpClient(), properties));
    }

    private OAuth2Service node() {
        return newNode().oauth2();
    }

    @Test
    void appsFlowsAndCredentialsLiveInTheDatabaseSealed() {
        var node = node();
        node.createApp(new OAuth2Service.NewApp("slack", "Slack", provider.authorizationUri(), provider.tokenUri(),
                List.of("chat:write"), true, "post", Map.of("user_scope", "identify"), List.of("slack.com"),
                FakeOAuth2Provider.CLIENT_ID, FakeOAuth2Provider.CLIENT_SECRET), "ana");
        var jdbc = new JdbcTemplate(dataSource);
        assertThat(jdbc.queryForObject("SELECT ciphertext FROM workflow_oauth2_app WHERE name = 'slack'", String.class))
                .doesNotContain(FakeOAuth2Provider.CLIENT_SECRET).doesNotContain(FakeOAuth2Provider.CLIENT_ID);
        var app = node.getApp("slack");
        assertThat(app.scopes()).containsExactly("chat:write");
        assertThat(app.clientAuthentication()).isEqualTo("post");
        assertThat(app.authorizationParameters()).containsEntry("user_scope", "identify");

        var start = node.startAuthorization(new OAuth2Service.AuthorizationRequest("slack-acme", "slack", null, null, null), "ana", null);
        var back = provider.consent(start.authorizationUrl());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM workflow_oauth2_authorization", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT state_hash FROM workflow_oauth2_authorization", String.class))
                .isNotEqualTo(back.get("state"));
        assertThat(node.complete(back.get("state"), back.get("code"), null, null, null).authorized()).isTrue();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM workflow_oauth2_authorization", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT ciphertext FROM workflow_credential WHERE name = 'slack-acme'", String.class))
                .doesNotContain("at-").doesNotContain("rt-");

        node.updateApp("slack", new OAuth2Service.AppChanges("Slack (acme)", null, null, List.of("chat:write", "channels:read"),
                null, null, null, null), "bo");
        assertThat(node.getApp("slack").scopes()).containsExactly("chat:write", "channels:read");

        // An abandoned flow is purged once expired.
        node.startAuthorization(new OAuth2Service.AuthorizationRequest("abandoned", "slack", null, null, null), "ana", null);
        clock.advance(Duration.ofMinutes(11));
        new JdbcOAuth2Repository(jdbc).purgeAuthorizations(Instant.now().plus(Duration.ofDays(1)));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM workflow_oauth2_authorization", Integer.class)).isZero();
    }

    @Test
    void twoNodesRefreshAnExpiredTokenOnce() throws Exception {
        var first = node();
        first.createApp(new OAuth2Service.NewApp("google", null, provider.authorizationUri(), provider.tokenUri(),
                List.of("sheets"), null, null, null, List.of("sheets.googleapis.com"), FakeOAuth2Provider.CLIENT_ID,
                FakeOAuth2Provider.CLIENT_SECRET), "ana");
        var start = first.startAuthorization(new OAuth2Service.AuthorizationRequest("sheets-acme", "google", null, null, null), "ana", null);
        var back = provider.consent(start.authorizationUrl());
        assertThat(first.complete(back.get("state"), back.get("code"), null, null, null).authorized()).isTrue();

        var credentials = List.of(newNode().credentials(), newNode().credentials());
        clock.advance(Duration.ofHours(2));
        provider.delayMillis = 200;
        var counter = new java.util.concurrent.atomic.AtomicInteger();
        var tokens = OAuth2ServiceTest.concurrently(12, () ->
                credentials.get(counter.getAndIncrement() % 2).access("sheets-acme").token());

        assertThat(provider.refreshes).hasValue(1);
        assertThat(tokens).containsOnly(tokens.get(0));
        assertThat(credentials.get(0).get("sheets-acme").status()).isEqualTo(CredentialStatus.ACTIVE);
        assertThat(credentials.get(0).audit("sheets-acme", 10)).filteredOn(e -> e.action().equals("refreshed")).hasSize(1);
    }

    @Test
    @org.junit.jupiter.api.Timeout(60)
    void aRefreshWhoseAnswerStallsHalfwayGivesTheLockToTheOtherNode() throws Exception {
        var first = node();
        first.createApp(new OAuth2Service.NewApp("google", null, provider.authorizationUri(), provider.tokenUri(),
                List.of("sheets"), null, null, null, List.of("sheets.googleapis.com"), FakeOAuth2Provider.CLIENT_ID,
                FakeOAuth2Provider.CLIENT_SECRET), "ana");
        var start = first.startAuthorization(new OAuth2Service.AuthorizationRequest("sheets-acme", "google", null, null, null), "ana", null);
        var back = provider.consent(start.authorizationUrl());
        assertThat(first.complete(back.get("state"), back.get("code"), null, null, null).authorized()).isTrue();
        clock.advance(Duration.ofHours(2));
        provider.refreshMode = FakeOAuth2Provider.RefreshMode.STALL_ONCE;
        var one = newNode().credentials();
        var other = newNode().credentials();

        try (var nodes = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var stalled = nodes.submit(() -> one.access("sheets-acme"));
            org.awaitility.Awaitility.await().until(() -> provider.refreshes.get() == 1);
            var waiting = nodes.submit(() -> other.access("sheets-acme").token());
            try {
                // Retried by the engine, as when the endpoint does not answer at all.
                assertThatThrownBy(() -> stalled.get(20, TimeUnit.SECONDS)).cause()
                        .isInstanceOfSatisfying(CredentialUnavailableException.class,
                                e -> assertThat(e.reason()).isEqualTo("UNREACHABLE"));
                assertThat(waiting.get(20, TimeUnit.SECONDS)).startsWith("at-");
            } finally {
                provider.close();
                nodes.shutdownNow();
            }
        }
    }

    @Test
    void aStateIsTakenOnce() {
        var repository = new JdbcOAuth2Repository(new JdbcTemplate(dataSource));
        var now = Instant.now();
        repository.insertAuthorization(new OAuth2Repository.PendingAuthorization("h1", "c", "app", "create", null,
                List.of("a.com"), "s", "https://x/cb", null, "ana", now, now.plusSeconds(600)));
        assertThat(repository.takeAuthorization("h1")).isPresent();
        assertThat(repository.takeAuthorization("h1")).isEmpty();

        // The flows of an app whose token endpoint changes are forgotten, and nobody else's.
        for (var app : List.of("app", "other")) {
            repository.insertAuthorization(new OAuth2Repository.PendingAuthorization("h-" + app, "c", app, "create", null,
                    List.of("a.com"), "s", "https://x/cb", null, "ana", now, now.plusSeconds(600)));
        }
        repository.discardAuthorizations("app");
        assertThat(repository.takeAuthorization("h-app")).isEmpty();
        assertThat(repository.takeAuthorization("h-other")).isPresent();
    }
}
