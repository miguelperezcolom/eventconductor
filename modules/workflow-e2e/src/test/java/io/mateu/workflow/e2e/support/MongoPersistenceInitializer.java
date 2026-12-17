package io.mateu.workflow.e2e.support;

import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.testcontainers.mongodb.MongoDBContainer;

import java.util.Map;
import java.util.UUID;

/**
 * Runs the memory-mode e2e suite on MongoDB: with {@code -De2e.persistence=mongo}, every context that would
 * run on {@code workflow.persistence=memory} runs on {@code mongo} instead, against one MongoDB container
 * (Testcontainers) shared by the run and a fresh database per context — the same scenarios and assertions,
 * proving the Mongo stores keep memory mode's contract. JPA contexts are left alone. Registered for every
 * context in {@code META-INF/spring.factories}; without the property it does nothing.
 *
 * <p>{@code -De2e.mongo.uri=mongodb://host:port} uses a running server instead of a container.
 */
public class MongoPersistenceInitializer implements ApplicationContextInitializer<ConfigurableApplicationContext> {

    private static MongoDBContainer container;

    @Override
    public void initialize(ConfigurableApplicationContext context) {
        if (!"mongo".equals(System.getProperty("e2e.persistence", ""))) {
            return;
        }
        var environment = context.getEnvironment();
        if (!"memory".equals(environment.getProperty("workflow.persistence", "memory"))) {
            return;
        }
        var database = "e2e_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        // The engine's excluder ran before this, on memory mode, and excluded Mongo's autoconfiguration.
        var excluded = java.util.Arrays.stream(environment.getProperty("spring.autoconfigure.exclude", String[].class, new String[0]))
                .map(String::trim).filter(c -> !c.contains(".mongodb.")).toList();
        environment.getPropertySources().addFirst(new MapPropertySource("e2e-mongo", Map.of(
                "workflow.persistence", "mongo",
                "spring.mongodb.uri", serverUri() + "/" + database,
                "spring.mongodb.database", database,
                "spring.autoconfigure.exclude", String.join(",", excluded))));
    }

    private static synchronized String serverUri() {
        var configured = System.getProperty("e2e.mongo.uri", "");
        if (!configured.isBlank()) {
            return configured.replaceAll("/+$", "");
        }
        if (container == null) {
            container = new MongoDBContainer("mongo:8.0");
            container.start();
        }
        return container.getConnectionString();
    }
}
