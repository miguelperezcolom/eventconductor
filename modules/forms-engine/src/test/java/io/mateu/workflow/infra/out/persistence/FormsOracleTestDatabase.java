package io.mateu.workflow.infra.out.persistence;

import com.zaxxer.hikari.HikariDataSource;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.oracle.OracleContainer;
import org.testcontainers.utility.DockerImageName;

import java.sql.DriverManager;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** One Oracle Database Free container, a fresh schema (user) for each caller; skipped without Docker. */
final class FormsOracleTestDatabase {

    private static final AtomicInteger USERS = new AtomicInteger();
    private static OracleContainer container;

    private FormsOracleTestDatabase() {
    }

    static synchronized HikariDataSource freshDatabase() {
        assumeTrue(!"false".equalsIgnoreCase(System.getProperty("workflow.tests.oracle")), "Oracle tests switched off");
        boolean docker;
        try {
            docker = DockerClientFactory.instance().isDockerAvailable();
        } catch (Throwable e) {
            docker = false;
        }
        assumeTrue(docker, "Docker is not available: Oracle tests are skipped");
        if (container == null) {
            var started = new OracleContainer(DockerImageName.parse("gvenzl/oracle-free:23-slim-faststart")).withPassword("secret");
            started.start();
            container = started;
        }
        var name = "F" + USERS.incrementAndGet();
        var sys = new Properties();
        sys.setProperty("user", "sys");
        sys.setProperty("password", "secret");
        sys.setProperty("internal_logon", "sysdba");
        try (var con = DriverManager.getConnection(container.getJdbcUrl(), sys); var st = con.createStatement()) {
            st.execute("CREATE USER " + name + " IDENTIFIED BY secret QUOTA UNLIMITED ON USERS");
            st.execute("GRANT CREATE SESSION, CREATE TABLE TO " + name);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        var ds = new HikariDataSource();
        ds.setJdbcUrl(container.getJdbcUrl());
        ds.setUsername(name);
        ds.setPassword("secret");
        ds.setMaximumPoolSize(4);
        return ds;
    }
}
