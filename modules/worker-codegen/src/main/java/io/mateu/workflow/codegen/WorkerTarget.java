package io.mateu.workflow.codegen;

import java.util.Arrays;
import java.util.Locale;

/**
 * What a worker is generated as. Every target is generated from the same task contract into a typed input,
 * a typed output, a handler interface and the wiring that serves it: the developer writes the handler's
 * body and nothing else.
 */
public enum WorkerTarget {
    /** A task module (Spring Boot, worker-api): a jar any Spring Boot service adds as a dependency. */
    SPRING_MODULE("spring-module", "Java — Spring Boot task module"),
    /** A standalone Spring Boot task service on Kafka (worker-kafka). */
    SPRING_SERVICE("spring-service", "Java — Spring Boot task service"),
    /** Plain Java, no framework: long-polls the engine's HTTP worker API. */
    JAVA_HTTP("java-http", "Java — plain, HTTP worker"),
    /** Quarkus: a CDI bean, started by a generated startup observer; HTTP worker API. */
    QUARKUS("quarkus", "Java — Quarkus, HTTP worker"),
    /** Micronaut: a {@code @Singleton} bean, started by a generated startup listener; HTTP worker API. */
    MICRONAUT("micronaut", "Java — Micronaut, HTTP worker"),
    /** Plain Java handler for an application that embeds the engine: registered through ServiceLoader. */
    JAVA_EMBEDDED("java-embedded", "Java — plain handler for an embedded engine"),
    /** Plain Java on the raw Kafka protocol (kafka-clients), no Spring. */
    JAVA_KAFKA("java-kafka", "Java — plain, Kafka worker"),
    /** Python, on the eventconductor-worker SDK (HTTP worker API). */
    PYTHON("python", "Python — HTTP worker"),
    /** TypeScript on Node, on the dependency-free eventconductor-worker client (HTTP worker API). */
    TYPESCRIPT("typescript", "TypeScript — Node, HTTP worker");

    private final String id;
    private final String label;

    WorkerTarget(String id, String label) {
        this.id = id;
        this.label = label;
    }

    /** The stable, lowercase id the IDEs, the Maven goal and the console pass around: {@code java-http}. */
    public String id() {
        return id;
    }

    /** What a person picks from: {@code Java — plain, HTTP worker}. */
    public String label() {
        return label;
    }

    /** Whether the worker talks to the engine over the HTTP worker API (and so needs it switched on). */
    public boolean usesHttpWorkerApi() {
        return this == JAVA_HTTP || this == QUARKUS || this == MICRONAUT || this == PYTHON || this == TYPESCRIPT;
    }

    public static WorkerTarget of(String id) {
        var wanted = id.trim().toLowerCase(Locale.ROOT).replace('_', '-');
        return Arrays.stream(values())
                .filter(t -> t.id.equals(wanted))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown worker target '" + id + "'; one of "
                        + Arrays.stream(values()).map(WorkerTarget::id).toList()));
    }
}
