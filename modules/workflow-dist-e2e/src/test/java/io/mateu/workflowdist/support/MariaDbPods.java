package io.mateu.workflowdist.support;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

import java.util.HashMap;
import java.util.Map;

/**
 * MariaDB for the pods of a test, as its server comes: in REPEATABLE READ. 11.8, where a row changed since the
 * transaction began is refused with error 1020 ({@code innodb_snapshot_isolation}, on since 11.6.2).
 */
public final class MariaDbPods {
    private static GenericContainer<?> container;
    private static int databases;

    private static synchronized String base() {
        if (container == null) {
            container = new GenericContainer<>("mariadb:" + System.getProperty("dist.mariadb.version", "11.8")).withExposedPorts(3306)
                    .withEnv("MARIADB_ROOT_PASSWORD", "secret")
                    .waitingFor(Wait.forLogMessage(".*ready for connections.*", 2));
            container.start();
        }
        return "jdbc:mariadb://" + container.getHost() + ":" + container.getMappedPort(3306) + "/";
    }

    public static synchronized String newDatabase() {
        var name = "dist" + (++databases);
        new JdbcTemplate(new DriverManagerDataSource(base(), "root", "secret"))
                .execute("CREATE DATABASE " + name + " CHARACTER SET utf8mb4 COLLATE utf8mb4_bin");
        return name;
    }

    public static JdbcTemplate jdbc(String database) {
        return new JdbcTemplate(new DriverManagerDataSource(base() + database, "root", "secret"));
    }

    /** @param readCommitted what the documentation asks for; false: the server's default */
    public static Map<String, Object> pod(String database, boolean readCommitted) {
        var p = new HashMap<String, Object>();
        p.put("spring.datasource.url", base() + database);
        p.put("spring.datasource.username", "root");
        p.put("spring.datasource.password", "secret");
        p.put("spring.datasource.driver-class-name", "org.mariadb.jdbc.Driver");
        p.put("spring.jpa.database-platform", "org.hibernate.dialect.MariaDBDialect");
        p.put("spring.jpa.hibernate.ddl-auto", "validate");
        p.put("workflow.schema.enabled", "true");
        p.put("spring.datasource.hikari.maximum-pool-size", "12");
        if (readCommitted) {
            p.put("spring.datasource.hikari.transaction-isolation", "TRANSACTION_READ_COMMITTED");
        }
        return p;
    }

    private MariaDbPods() {
    }
}
