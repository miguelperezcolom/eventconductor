package io.mateu.workflow.integration.credentials;

import io.mateu.workflow.schema.ManagedSchema;
import io.mateu.workflow.schema.ManagedSchemaInitializer;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.net.http.HttpClient;
import java.time.Clock;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** The JDBC store against the shipped migration, applied the way the auto-configuration applies it. */
class JdbcCredentialRepositoryTest {

    /** An empty database; H2 here, a real one in the subclasses. */
    javax.sql.DataSource newDatabase() {
        var h2 = new JdbcDataSource();
        h2.setURL("jdbc:h2:mem:credentials-" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        return h2;
    }

    @Test
    void storesSealedAndReadsBack() throws Exception {
        var dataSource = newDatabase();
        new ManagedSchemaInitializer(new ManagedSchema("credentials", CredentialsAutoConfiguration.LOCATION,
                CredentialsAutoConfiguration.HISTORY_TABLE), dataSource).afterPropertiesSet();
        var jdbc = new JdbcTemplate(dataSource);
        var repository = new JdbcCredentialRepository(jdbc);
        var service = new CredentialService(repository,
                new CredentialCipher(MasterKeyCredentialKeyProvider.of(CredentialCipherTest.KEY_B)), name -> List.of(),
                HttpClient.newHttpClient(), Clock.systemUTC());

        service.create(new CredentialService.NewCredential("stripe", "api-key", "Stripe live", List.of("api.stripe.com"),
                Map.of("header", "Authorization"), Map.of("value", "Bearer sk_live_1")), "ana");
        assertThat(jdbc.queryForObject("SELECT ciphertext FROM workflow_credential WHERE name = 'stripe'", String.class))
                .doesNotContain("sk_live_1");
        assertThat(service.access("stripe").value()).isEqualTo("Bearer sk_live_1");
        service.rotate("stripe", Map.of("value", "Bearer sk_live_2"), "bo");
        service.update("stripe", new CredentialService.CredentialChanges(null, List.of("api.stripe.com", "files.stripe.com"), null), "bo");
        var read = service.get("stripe");
        assertThat(read.hosts()).containsExactly("api.stripe.com", "files.stripe.com");
        assertThat(read.settings()).containsEntry("header", "Authorization");
        assertThat(read.lastUsedAt()).isNotNull();
        assertThat(service.access("stripe").value()).isEqualTo("Bearer sk_live_2");
        assertThat(service.audit("stripe", 10)).extracting(CredentialAuditEntry::action)
                .containsExactlyInAnyOrder("created", "rotated", "updated");
        service.delete("stripe", "bo");
        assertThat(repository.find("stripe")).isEmpty();
        assertThat(repository.auditOf("stripe", 10)).hasSize(4);
    }
}
