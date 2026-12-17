package io.mateu.workflow.infra.out.persistence;

import com.zaxxer.hikari.HikariDataSource;
import io.mateu.workflow.schema.ManagedSchema;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.oracle.OracleContainer;
import org.testcontainers.utility.DockerImageName;

import java.sql.DriverManager;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * One Oracle Database Free container for the whole test JVM and a fresh, empty schema (an Oracle user)
 * for every caller, as {@link PostgresTestDatabase} does for PostgreSQL. The user gets what a DBA grants
 * the engine's user in a deployment — sessions, tables, {@code DBMS_LOCK} — and its schema comes from the
 * engine's own Oracle migrations ({@code db/vendor/oracle/workflow}), applied through {@link ManagedSchema}.
 *
 * <p>Skipped without Docker, or with {@code -Dworkflow.tests.oracle=false}.
 */
final class OracleTestDatabase {

    static final DockerImageName IMAGE = DockerImageName.parse("gvenzl/oracle-free:23-slim-faststart");
    private static final AtomicInteger USERS = new AtomicInteger();

    private static OracleContainer container;
    private static Boolean dockerAvailable;

    private OracleTestDatabase() {
    }

    static synchronized void assumeDocker() {
        assumeTrue(!"false".equalsIgnoreCase(System.getProperty("workflow.tests.oracle")),
                "Oracle tests switched off (-Dworkflow.tests.oracle=false)");
        if (dockerAvailable == null) {
            boolean available;
            try {
                available = DockerClientFactory.instance().isDockerAvailable();
            } catch (Throwable e) {
                available = false;
            }
            dockerAvailable = available;
        }
        assumeTrue(dockerAvailable, "Docker is not available: Oracle tests are skipped");
    }

    private static synchronized OracleContainer container() {
        assumeDocker();
        if (container == null) {
            var started = new OracleContainer(IMAGE).withPassword("secret");
            started.start();
            container = started;
        }
        return container;
    }

    /** A new, empty schema (no tables), behind a small Hikari pool. */
    static HikariDataSource freshDatabase() {
        return freshDatabase(true);
    }

    /** {@link #freshDatabase()}, with or without the DBMS_LOCK grant a DBA has to give. */
    static HikariDataSource freshDatabase(boolean lockGrant) {
        var c = container();
        var name = "T" + USERS.incrementAndGet();
        var sys = new Properties();
        sys.setProperty("user", "sys");
        sys.setProperty("password", "secret");
        sys.setProperty("internal_logon", "sysdba");
        try (var con = DriverManager.getConnection(c.getJdbcUrl(), sys); var statement = con.createStatement()) {
            statement.execute("CREATE USER " + name + " IDENTIFIED BY secret QUOTA UNLIMITED ON USERS");
            statement.execute("GRANT CREATE SESSION, CREATE TABLE TO " + name);
            if (lockGrant) {
                statement.execute("GRANT EXECUTE ON SYS.DBMS_LOCK TO " + name);
            }
        } catch (Exception e) {
            throw new IllegalStateException("Could not create test schema " + name, e);
        }
        var ds = new HikariDataSource();
        ds.setJdbcUrl(c.getJdbcUrl());
        ds.setUsername(name);
        ds.setPassword("secret");
        ds.setMaximumPoolSize(8);
        ds.setPoolName("oracle-test-" + name);
        return ds;
    }

    /** A new schema with the engine's Oracle migrations applied, as a deployment would have it. */
    static HikariDataSource freshMigratedDatabase() {
        var ds = freshDatabase();
        new ManagedSchema("workflow", "classpath:db/migration/workflow", "eventconductor_schema_history").migrate(ds);
        return ds;
    }
}
