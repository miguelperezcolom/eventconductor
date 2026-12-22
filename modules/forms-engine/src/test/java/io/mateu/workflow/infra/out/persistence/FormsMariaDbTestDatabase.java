package io.mateu.workflow.infra.out.persistence;

import com.zaxxer.hikari.HikariDataSource;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.MariaDBContainer;
import org.testcontainers.utility.DockerImageName;

import java.sql.DriverManager;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * One PostgreSQL container for the test JVM and a fresh, empty database on it per caller — the forms
 * engine's twin of the workflow engine's {@code PostgresTestDatabase}. Without Docker (or with
 * {@code -Dworkflow.tests.mariadb=false}) every caller is skipped, never failed.
 */
final class FormsMariaDbTestDatabase {

    private static final DockerImageName IMAGE = DockerImageName.parse("mariadb:11.4");
    private static final AtomicInteger DATABASES = new AtomicInteger();

    private static MariaDBContainer<?> container;
    private static Boolean dockerAvailable;

    private FormsMariaDbTestDatabase() {
    }

    static synchronized void assumeDocker() {
        assumeTrue(!"false".equalsIgnoreCase(System.getProperty("workflow.tests.mariadb")),
                "MariaDB tests switched off (-Dworkflow.tests.mariadb=false)");
        if (dockerAvailable == null) {
            boolean available;
            try {
                available = DockerClientFactory.instance().isDockerAvailable();
            } catch (Throwable e) {
                available = false;
            }
            dockerAvailable = available;
        }
        assumeTrue(dockerAvailable, "Docker is not available: MariaDB tests are skipped");
    }

    private static synchronized MariaDBContainer<?> container() {
        assumeDocker();
        if (container == null) {
            var started = new MariaDBContainer<>(IMAGE)
                    .withDatabaseName("forms")
                    .withUsername("root")
                    .withPassword("secret");
            started.start();
            container = started;
        }
        return container;
    }

    /** A new, empty database (no schema), behind a small Hikari pool. */
    static HikariDataSource freshDatabase() {
        var c = container();
        var name = "f" + DATABASES.incrementAndGet();
        try (var con = DriverManager.getConnection(c.getJdbcUrl(), c.getUsername(), c.getPassword());
             var statement = con.createStatement()) {
            statement.execute("CREATE DATABASE " + name + " CHARACTER SET utf8mb4 COLLATE utf8mb4_bin");
        } catch (Exception e) {
            throw new IllegalStateException("Could not create test database " + name, e);
        }
        var ds = new HikariDataSource();
        ds.setJdbcUrl("jdbc:mariadb://" + c.getHost() + ":" + c.getMappedPort(3306) + "/" + name);
        ds.setUsername(c.getUsername());
        ds.setPassword(c.getPassword());
        ds.setMaximumPoolSize(4);
        ds.setPoolName("forms-pg-test-" + name);
        return ds;
    }
}
