package io.mateu.workflow.integration.credentials;

import io.mateu.workflow.schema.ManagedSchema;
import io.mateu.workflow.schema.ManagedSchemaInitializer;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.jdbc.core.JdbcTemplate;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * One credential whose provider rotates refresh tokens, used and changed by two engine nodes at once: the token a
 * refresh has just stored is never lost, or a person has to authorise the credential again. H2 here, the other
 * stores in the subclasses.
 */
@Timeout(120)
class CredentialOfTwoNodesTest {

    private static final String NAME = "sheets-acme";

    private FakeOAuth2Provider provider;
    private final MutableClock clock = new MutableClock();
    private CredentialService one;
    private CredentialService other;

    /** The two stores of one node, over the shared database. */
    record Stores(CredentialRepository credentials, OAuth2Repository oauth2) {
    }

    /** An empty database and, from it, a node's stores each time it is asked. */
    java.util.function.Supplier<Stores> newDatabase() throws Exception {
        var h2 = new JdbcDataSource();
        h2.setURL("jdbc:h2:mem:two-nodes-" + System.nanoTime() + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=20000");
        return jdbc(h2);
    }

    static java.util.function.Supplier<Stores> jdbc(javax.sql.DataSource dataSource) throws Exception {
        new ManagedSchemaInitializer(new ManagedSchema("credentials", CredentialsAutoConfiguration.LOCATION,
                CredentialsAutoConfiguration.HISTORY_TABLE), dataSource).afterPropertiesSet();
        return () -> {
            var jdbc = new JdbcTemplate(dataSource);
            return new Stores(new JdbcCredentialRepository(jdbc), new JdbcOAuth2Repository(jdbc));
        };
    }

    @BeforeEach
    void anExpiredCredential() throws Exception {
        var database = newDatabase();
        provider = new FakeOAuth2Provider();
        one = node(database.get());
        other = node(database.get());
        clock.advance(Duration.ofHours(2));
        provider.arrivals.set(0);
    }

    @AfterEach
    void stop() {
        if (provider != null) {
            provider.close();
        }
    }

    private CredentialService node(Stores stores) {
        var credentials = new CredentialService(stores.credentials(),
                new CredentialCipher(MasterKeyCredentialKeyProvider.of(CredentialCipherTest.KEY_B)), name -> List.of(),
                HttpClient.newHttpClient(), clock);
        var properties = new CredentialsProperties.OAuth2();
        properties.setRedirectUri(OAuth2ServiceTest.REDIRECT);
        var oauth2 = new OAuth2Service(credentials, stores.oauth2(), HttpClient.newHttpClient(), properties);
        if (stores.credentials().find(NAME).isEmpty()) {
            oauth2.createApp(new OAuth2Service.NewApp("google", null, provider.authorizationUri(), provider.tokenUri(),
                    List.of("sheets"), null, null, null, List.of("sheets.googleapis.com"), FakeOAuth2Provider.CLIENT_ID,
                    FakeOAuth2Provider.CLIENT_SECRET), "ana");
            var start = oauth2.startAuthorization(new OAuth2Service.AuthorizationRequest(NAME, "google", null, null, null), "ana", null);
            var back = provider.consent(start.authorizationUrl());
            assertThat(oauth2.complete(back.get("state"), back.get("code"), null, null, null).authorized()).isTrue();
        }
        return credentials;
    }

    @Test
    void theyRefreshItOnce() throws Exception {
        provider.delayMillis = 300;
        var turn = new AtomicInteger();
        var tokens = OAuth2ServiceTest.concurrently(8, () ->
                (turn.getAndIncrement() % 2 == 0 ? one : other).access(NAME).token());

        assertThat(provider.refreshes).hasValue(1);
        assertThat(tokens).containsOnly(tokens.get(0));
        stillRefreshable();
    }

    @Test
    void aDescriptionEditedDuringARefreshKeepsTheNewToken() throws Exception {
        duringARefresh(node -> node.update(NAME, new CredentialService.CredentialChanges("used by finance", null, null), "ana"));
        assertThat(one.get(NAME).description()).isEqualTo("used by finance");
        stillRefreshable();
    }

    @Test
    void disabledDuringARefreshAndEnabledLaterItKeepsTheNewToken() throws Exception {
        duringARefresh(node -> node.disable(NAME, "audit", "ana"));
        assertThat(one.get(NAME).status()).isEqualTo(CredentialStatus.DISABLED);
        one.enable(NAME, "ana");
        stillRefreshable();
    }

    /** {@code change} is asked of the other node while the first waits for the provider's answer. */
    private void duringARefresh(Consumer<CredentialService> change) throws Exception {
        provider.delayMillis = 1500;
        var refresh = CompletableFuture.supplyAsync(() -> one.access(NAME).token());
        await().atMost(20, TimeUnit.SECONDS).until(() -> provider.arrivals.get() == 1);
        change.accept(other);
        assertThat(refresh.get(30, TimeUnit.SECONDS)).startsWith("at-");
        assertThat(provider.refreshes).hasValue(1);
    }

    private void stillRefreshable() {
        provider.delayMillis = 0;
        clock.advance(Duration.ofHours(2));
        assertThat(other.access(NAME).token()).startsWith("at-");
        assertThat(one.get(NAME).status()).isEqualTo(CredentialStatus.ACTIVE);
        assertThat(provider.refreshes).hasValue(2);
    }
}
