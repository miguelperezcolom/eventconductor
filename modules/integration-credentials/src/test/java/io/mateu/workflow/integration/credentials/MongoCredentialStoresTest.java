package io.mateu.workflow.integration.credentials;

import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;

import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The credential and OAuth2 stores on MongoDB ({@code workflow.credentials.persistence=mongo}): sealed at rest,
 * audited, a consent taken once. Skipped without Docker (or -Dworkflow.tests.mongo.uri).
 */
class MongoCredentialStoresTest {

    private static org.testcontainers.mongodb.MongoDBContainer container;
    private static com.mongodb.client.MongoClient client;

    static synchronized MongoTemplate freshDatabase() {
        if (client == null) {
            var uri = System.getProperty("workflow.tests.mongo.uri", "");
            if (uri.isBlank()) {
                boolean docker;
                try {
                    docker = org.testcontainers.DockerClientFactory.instance().isDockerAvailable();
                } catch (Throwable e) {
                    docker = false;
                }
                org.junit.jupiter.api.Assumptions.assumeTrue(docker, "Docker is not available: MongoDB tests are skipped");
                container = new org.testcontainers.mongodb.MongoDBContainer("mongo:8.0");
                container.start();
                uri = container.getConnectionString();
            }
            client = com.mongodb.client.MongoClients.create(uri);
        }
        return new MongoTemplate(client, "t_" + System.nanoTime());
    }

    @Test
    void storesSealedAndReadsBack() {
        var mongo = freshDatabase();
        var repository = new MongoCredentialRepository(mongo);
        var service = new CredentialService(repository,
                new CredentialCipher(MasterKeyCredentialKeyProvider.of(CredentialCipherTest.KEY_B)), name -> List.of(),
                HttpClient.newHttpClient(), Clock.systemUTC());

        service.create(new CredentialService.NewCredential("stripe", "api-key", "Stripe live", List.of("api.stripe.com"),
                Map.of("header", "Authorization"), Map.of("value", "Bearer sk_live_1")), "ana");
        assertThat(repository.insert(repository.find("stripe").orElseThrow())).isFalse();
        var raw = mongo.findById("stripe", Document.class, MongoCredentialRepository.CREDENTIALS);
        assertThat(raw.toJson()).doesNotContain("sk_live_1");
        assertThat(service.access("stripe").value()).isEqualTo("Bearer sk_live_1");
        service.update("stripe", new CredentialService.CredentialChanges(null, List.of("api.stripe.com", "files.stripe.com"), null,
                Map.of("value", "Bearer sk_live_2")), "bo");
        var read = service.get("stripe");
        assertThat(read.hosts()).containsExactly("api.stripe.com", "files.stripe.com");
        assertThat(read.lastUsedAt()).isNotNull();
        assertThat(service.access("stripe").value()).isEqualTo("Bearer sk_live_2");
        assertThat(repository.findAll()).extracting(Credential::name).containsExactly("stripe");
        assertThat(service.audit("stripe", 2)).hasSize(2);
        service.delete("stripe", "bo");
        assertThat(repository.find("stripe")).isEmpty();
        assertThat(repository.auditOf("stripe", 0)).isEmpty();
    }

    @Test
    void appsAndConsentsAreKeptAndAConsentIsTakenOnce() {
        var repository = new MongoOAuth2Repository(freshDatabase());
        var now = Instant.parse("2026-12-17T10:00:00Z");
        var app = new OAuth2Repository.StoredApp(new OAuth2App("slack", "Slack", "https://slack.com/oauth", "https://slack.com/token",
                List.of("chat:write"), true, "post", Map.of(), List.of("slack.com"), "api", now, "ana", now, "ana"),
                new SealedSecrets("master", "wrapped", "cipher"));
        assertThat(repository.insertApp(app)).isTrue();
        assertThat(repository.insertApp(app)).isFalse();
        repository.updateApp(app);
        assertThat(repository.findApp("slack")).contains(app);
        assertThat(repository.findAllApps()).extracting(OAuth2App::name).containsExactly("slack");
        repository.deleteApp("slack");
        assertThat(repository.findApp("slack")).isEmpty();

        repository.insertAuthorization(new OAuth2Repository.PendingAuthorization("h1", "c", "app", "create", null,
                List.of("a.com"), "s", "https://x/cb", null, "ana", now, now.plusSeconds(600)));
        repository.insertAuthorization(new OAuth2Repository.PendingAuthorization("h2", "c", "app", "create", null,
                List.of("a.com"), "s", "https://x/cb", null, "ana", now, now.plusSeconds(60)));
        assertThat(repository.takeAuthorization("h1")).isPresent();
        assertThat(repository.takeAuthorization("h1")).isEmpty();
        repository.purgeAuthorizations(now.plusSeconds(120));
        assertThat(repository.takeAuthorization("h2")).isEmpty();
    }

    @Test
    void theConsentsOfOneAppAreDiscarded() {
        var repository = new MongoOAuth2Repository(freshDatabase());
        var now = Instant.parse("2026-12-17T10:00:00Z");
        for (var app : List.of("app", "other")) {
            repository.insertAuthorization(new OAuth2Repository.PendingAuthorization("h-" + app, "c", app, "create", null,
                    List.of("a.com"), "s", "https://x/cb", null, "ana", now, now.plusSeconds(600)));
        }
        repository.discardAuthorizations("app");
        assertThat(repository.takeAuthorization("h-app")).isEmpty();
        assertThat(repository.takeAuthorization("h-other")).isPresent();
    }
}
