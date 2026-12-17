package io.mateu.workflow.integration.credentials;

import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.MariaDBContainer;
import org.testcontainers.utility.DockerImageName;

import javax.sql.DataSource;
import java.sql.DriverManager;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** One MariaDB container for the module's tests, a fresh database for each caller; skipped without Docker. */
final class CredentialsMariaDb {

    private static final AtomicInteger DATABASES = new AtomicInteger();
    private static MariaDBContainer<?> container;

    private CredentialsMariaDb() {
    }

    static synchronized DataSource freshDatabase() {
        assumeTrue(!"false".equalsIgnoreCase(System.getProperty("workflow.tests.mariadb")), "MariaDB tests switched off");
        boolean docker;
        try {
            docker = DockerClientFactory.instance().isDockerAvailable();
        } catch (Throwable e) {
            docker = false;
        }
        assumeTrue(docker, "Docker is not available: MariaDB tests are skipped");
        if (container == null) {
            var started = new MariaDBContainer<>(DockerImageName.parse("mariadb:11.4")).withUsername("root").withPassword("secret");
            started.start();
            container = started;
        }
        var name = "c" + DATABASES.incrementAndGet();
        try (var con = DriverManager.getConnection(container.getJdbcUrl(), "root", "secret"); var st = con.createStatement()) {
            st.execute("CREATE DATABASE " + name + " CHARACTER SET utf8mb4 COLLATE utf8mb4_bin");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        var ds = new DriverManagerDataSource("jdbc:mariadb://" + container.getHost() + ":" + container.getMappedPort(3306)
                + "/" + name + "?sessionVariables=transaction_isolation='READ-COMMITTED'", "root", "secret");
        return ds;
    }
}
