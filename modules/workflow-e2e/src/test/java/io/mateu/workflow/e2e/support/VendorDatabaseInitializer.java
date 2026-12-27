package io.mateu.workflow.e2e.support;

import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;

import java.sql.DriverManager;
import java.util.HashMap;
import java.util.UUID;

/**
 * Runs the JPA end-to-end suite on another database than H2, when the build asks for one:
 *
 * <pre>
 * mvn -pl modules/workflow-e2e -Pdb-tests test -Dtest='*JpaE2eTest' \
 *     -De2e.database=mariadb -De2e.jdbc.url=jdbc:mariadb://localhost:3306/ -De2e.jdbc.user=root -De2e.jdbc.password=secret
 * </pre>
 *
 * Every application context gets a database of its own, created here (the suite dirties its context
 * after each test, so that is a fresh one per test), and its schema comes from the engine's own
 * migrations for that database — exactly as a deployment gets it — with Hibernate only validating.
 * Without {@code e2e.database} this does nothing and the suite runs on H2 as always.
 */
public class VendorDatabaseInitializer implements ApplicationContextInitializer<ConfigurableApplicationContext> {

    @Override
    public void initialize(ConfigurableApplicationContext context) {
        var vendor = System.getProperty("e2e.database", "");
        if (vendor.isBlank() || "h2".equals(vendor)) {
            return;
        }
        var url = System.getProperty("e2e.jdbc.url");
        var user = System.getProperty("e2e.jdbc.user");
        var password = System.getProperty("e2e.jdbc.password");
        var name = "e2e_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        var properties = new HashMap<String, Object>();
        switch (vendor) {
            case "postgres" -> {
                execute(url, user, password, "CREATE DATABASE " + name);
                properties.put("spring.datasource.url", url.replaceAll("/[^/]*$", "/") + name);
                properties.put("spring.datasource.username", user);
                properties.put("spring.datasource.password", password);
                properties.put("spring.datasource.driver-class-name", "org.postgresql.Driver");
                properties.put("spring.jpa.database-platform", "org.hibernate.dialect.PostgreSQLDialect");
            }
            case "mariadb" -> {
                execute(url, user, password, "CREATE DATABASE " + name + " CHARACTER SET utf8mb4 COLLATE utf8mb4_bin");
                properties.put("spring.datasource.url", url.replaceAll("/[^/]*$", "/") + name);
                properties.put("spring.datasource.username", user);
                properties.put("spring.datasource.password", password);
                properties.put("spring.datasource.driver-class-name", "org.mariadb.jdbc.Driver");
                properties.put("spring.jpa.database-platform", "org.hibernate.dialect.MariaDBDialect");
            }
            case "oracle" -> {
                execute(url, user, password, "CREATE USER " + name + " IDENTIFIED BY secret QUOTA UNLIMITED ON USERS");
                execute(url, user, password, "GRANT CREATE SESSION, CREATE TABLE TO " + name);
                execute(url, user, password, "GRANT EXECUTE ON SYS.DBMS_LOCK TO " + name);
                properties.put("spring.datasource.url", url);
                properties.put("spring.datasource.username", name);
                properties.put("spring.datasource.password", "secret");
                properties.put("spring.datasource.driver-class-name", "oracle.jdbc.OracleDriver");
                properties.put("spring.jpa.database-platform", "org.hibernate.dialect.OracleDialect");
            }
            default -> throw new IllegalStateException("Unknown e2e.database: " + vendor);
        }
        properties.put("spring.datasource.hikari.transaction-isolation",
                System.getProperty("e2e.jdbc.isolation", "TRANSACTION_READ_COMMITTED"));
        properties.put("spring.datasource.hikari.maximum-pool-size", "10");
        // Oracle: the migrations own the schema and Hibernate does not validate it (its TEXT mappings are CLOBs
        // there), which is how the configuration reference tells Oracle deployments to run.
        properties.put("spring.jpa.hibernate.ddl-auto",
                System.getProperty("e2e.ddl-auto", "oracle".equals(vendor) ? "none" : "validate"));
        properties.put("workflow.schema.enabled", "true");
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("e2e-database", properties));
    }

    private static void execute(String url, String user, String password, String sql) {
        try (var connection = DriverManager.getConnection(url, user, password);
             var statement = connection.createStatement()) {
            statement.execute(sql);
        } catch (Exception e) {
            throw new IllegalStateException("Could not prepare the e2e database: " + sql, e);
        }
    }
}
