package io.mateu.workflow.integration.credentials;

import org.junit.jupiter.api.AfterAll;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** The same tests, on PostgreSQL. Skipped without Docker. */
class CredentialOfTwoNodesPostgresTest extends CredentialOfTwoNodesTest {

    private static PostgreSQLContainer<?> container;

    @Override
    java.util.function.Supplier<Stores> newDatabase() throws Exception {
        if (container == null) {
            assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker is not available: PostgreSQL tests are skipped");
            container = new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"));
            container.start();
        }
        var admin = new DriverManagerDataSource(container.getJdbcUrl(), container.getUsername(), container.getPassword());
        var schema = "c" + System.nanoTime();
        new org.springframework.jdbc.core.JdbcTemplate(admin).execute("CREATE SCHEMA " + schema);
        return jdbc(new DriverManagerDataSource(container.getJdbcUrl() + "&currentSchema=" + schema,
                container.getUsername(), container.getPassword()));
    }

    @AfterAll
    static void stopContainer() {
        if (container != null) {
            container.stop();
            container = null;
        }
    }
}
