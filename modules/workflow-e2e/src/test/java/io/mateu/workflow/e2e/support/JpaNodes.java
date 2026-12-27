package io.mateu.workflow.e2e.support;

import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Several engine nodes, one after another or together, on one SQL database: H2, or with
 * {@code -De2e.database=postgres} (and the {@code e2e.jdbc.*} of {@link VendorDatabaseInitializer}) PostgreSQL.
 */
public final class JpaNodes {

    private JpaNodes() {
    }

    /** The properties that point a node at a new, empty database. */
    public static List<String> freshDatabase() {
        var name = "nodes_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        if (!"postgres".equals(System.getProperty("e2e.database", ""))) {
            return List.of("--spring.datasource.url=jdbc:h2:mem:" + name + ";DB_CLOSE_DELAY=-1;MODE=PostgreSQL",
                    "--spring.datasource.driver-class-name=org.h2.Driver",
                    "--spring.jpa.database-platform=org.hibernate.dialect.H2Dialect",
                    "--spring.jpa.hibernate.ddl-auto=update", "--spring.flyway.enabled=false");
        }
        var url = System.getProperty("e2e.jdbc.url");
        var user = System.getProperty("e2e.jdbc.user");
        var password = System.getProperty("e2e.jdbc.password");
        try (var connection = DriverManager.getConnection(url, user, password);
             var statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE " + name);
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException(e);
        }
        return List.of("--spring.datasource.url=" + url.replaceAll("/[^/]*$", "/") + name,
                "--spring.datasource.username=" + user, "--spring.datasource.password=" + password,
                "--spring.datasource.driver-class-name=org.postgresql.Driver",
                "--spring.jpa.database-platform=org.hibernate.dialect.PostgreSQLDialect",
                "--spring.jpa.hibernate.ddl-auto=validate", "--workflow.schema.enabled=true");
    }

    public static ConfigurableApplicationContext node(List<String> database, String... extra) {
        var args = new ArrayList<>(List.of("--workflow.persistence=jpa", "--workflow.outbox-poll-interval-ms=50"));
        args.addAll(database);
        args.addAll(List.of(extra));
        return new SpringApplicationBuilder(io.mateu.e2ejpa.durability.JpaE2eTestApplication.class, E2eConfig.class).web(WebApplicationType.NONE)
                .run(args.toArray(String[]::new));
    }
}
