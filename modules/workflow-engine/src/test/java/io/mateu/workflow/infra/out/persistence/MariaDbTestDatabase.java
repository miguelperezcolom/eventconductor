package io.mateu.workflow.infra.out.persistence;

import com.zaxxer.hikari.HikariDataSource;
import io.mateu.workflow.schema.ManagedSchema;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.MariaDBContainer;
import org.testcontainers.utility.DockerImageName;

import java.sql.DriverManager;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * One MariaDB container for the whole test JVM and a fresh, empty database on it for every caller, as
 * {@link PostgresTestDatabase} does for PostgreSQL. The schema comes from the engine's own MariaDB
 * migrations ({@code db/vendor/mariadb/workflow}), applied through {@link ManagedSchema} exactly as a
 * deployment applies them — so these tests also check that the database is recognised.
 *
 * <p>Skipped without Docker, or with {@code -Dworkflow.tests.mariadb=false}.
 */
final class MariaDbTestDatabase {

    /** The oldest MariaDB LTS still supported upstream would do; this is the one CI runs. */
    static final DockerImageName IMAGE = DockerImageName.parse("mariadb:11.4");
    private static final AtomicInteger DATABASES = new AtomicInteger();

    private static MariaDBContainer<?> container;
    private static Boolean dockerAvailable;

    private MariaDbTestDatabase() {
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
                    .withDatabaseName("workflow")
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
        var name = "t" + DATABASES.incrementAndGet();
        try (var con = DriverManager.getConnection(c.getJdbcUrl(), c.getUsername(), c.getPassword());
             var statement = con.createStatement()) {
            // Not the collation the tables need: they must ask for it themselves, whatever the database's default is.
            statement.execute("CREATE DATABASE " + name + " CHARACTER SET latin1 COLLATE latin1_swedish_ci");
        } catch (Exception e) {
            throw new IllegalStateException("Could not create test database " + name, e);
        }
        var ds = new HikariDataSource();
        ds.setJdbcUrl("jdbc:mariadb://" + c.getHost() + ":" + c.getMappedPort(3306) + "/" + name);
        ds.setUsername(c.getUsername());
        ds.setPassword(c.getPassword());
        ds.setMaximumPoolSize(8);
        ds.setPoolName("maria-test-" + name);
        ds.setTransactionIsolation("TRANSACTION_READ_COMMITTED");
        return ds;
    }

    /** A new database with the engine's MariaDB migrations applied, as a deployment would have it. */
    static HikariDataSource freshMigratedDatabase() {
        var ds = freshDatabase();
        new ManagedSchema("workflow", "classpath:db/migration/workflow", "eventconductor_schema_history").migrate(ds);
        return ds;
    }
}
