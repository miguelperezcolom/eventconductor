package io.mateu.workflowdist.support;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** An orchestrator pod in a JVM of its own (see ChildPodMain), with the settings of DistInfra.startOrchestrator. */
public final class ChildPod implements AutoCloseable {

    private static int counter;

    public final Path log;
    private final Process process;

    private ChildPod(Process process, Path log) {
        this.process = process;
        this.log = log;
    }

    public static Map<String, Object> settings() {
        var p = new LinkedHashMap<String, Object>();
        p.put("spring.main.banner-mode", "off");
        p.put("workflow.mode", "kafka");
        p.put("workflow.persistence", "jpa");
        p.put("workflow.outbox-poll-interval-ms", "200");
        p.put("workflow.timeout-scan-interval-ms", "250");
        p.put("spring.datasource.url", DistInfra.jdbcUrlFor("workflow"));
        p.put("spring.datasource.username", DistInfra.postgresUsername());
        p.put("spring.datasource.password", DistInfra.postgresPassword());
        p.put("spring.datasource.hikari.maximum-pool-size", "12");
        p.put("spring.jpa.hibernate.ddl-auto", "update");
        p.put("workflow.schema.enabled", "false"); // Flyway is on the classpath for MariaDbPods
        p.put("spring.jpa.open-in-view", "false");
        p.put("spring.cloud.function.definition", "consumeOutbox;consumeUpstream;consumeWorkerEvent");
        p.put("spring.cloud.stream.kafka.binder.brokers", DistInfra.kafkaBootstrapServers());
        p.put("spring.cloud.stream.bindings.consumeWorkerEvent-in-0.destination", "http-calls,event-publications");
        p.put("spring.cloud.stream.bindings.consumeWorkerEvent-in-0.group", "orchestrator-builtin-workers");
        for (var b : List.of("Outbox", "Upstream")) {
            var binding = "spring.cloud.stream.bindings.consume" + b + "-in-0.";
            p.put(binding + "destination", b.toLowerCase());
            p.put(binding + "group", "orchestrator-" + b.toLowerCase());
            p.put(binding + "consumer.batch-mode", "true");
            p.put(binding + "consumer.concurrency", "3");
        }
        p.put("spring.cloud.stream.bindings.upstream.destination", "upstream");
        p.put("spring.cloud.stream.bindings.downstream.destination", "downstream");
        p.put("spring.cloud.stream.bindings.outbox.destination", "outbox");
        p.put("spring.cloud.stream.bindings.deadLetter.destination", "dead-letter");
        p.put("spring.autoconfigure.exclude", "io.mateu.workflow.autoconfigure.WorkflowMetricsAutoConfiguration");
        p.put("workflow.poll.enabled", "false");
        p.put("logging.level.root", "WARN");
        return p;
    }

    public static ChildPod start(Map<String, Object> overrides, String... jvmArgs) {
        return start(System.getProperty("java.class.path"), overrides, jvmArgs);
    }

    private static synchronized ChildPod start(String classpath, Map<String, Object> overrides, String... jvmArgs) {
        try {
            var name = "child-pod-" + (++counter);
            var settings = settings();
            settings.put("spring.application.name", name);
            settings.putAll(overrides);
            var command = new ArrayList<String>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-Xmx384m", "-XX:TieredStopAtLevel=1"));
            command.addAll(List.of(jvmArgs));
            command.addAll(List.of("-cp", classpath, "io.mateu.workflowdist.support.orchestrator.ChildPodMain"));
            settings.forEach((k, v) -> command.add("--" + k + "=" + v));
            var log = Path.of("target", name + ".log").toAbsolutePath();
            Files.createDirectories(log.getParent());
            var process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start();
            Runtime.getRuntime().addShutdownHook(new Thread(process::destroyForcibly));
            return new ChildPod(process, log);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public ChildPod awaitReady() {
        var deadline = System.currentTimeMillis() + 120_000;
        while (System.currentTimeMillis() < deadline) {
            try {
                if (Files.readString(log).contains("CHILD-POD-READY")) {
                    return this;
                }
                if (!process.isAlive()) {
                    throw new IllegalStateException("The pod died at startup: " + log);
                }
                Thread.sleep(200);
            } catch (java.io.IOException e) {
                throw new IllegalStateException(e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
        throw new IllegalStateException("The pod is not ready: " + log);
    }

    /** SIGKILL: no orderly close, no commit, no leave-group. */
    public void kill() {
        process.destroyForcibly();
        try {
            process.waitFor(20, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public boolean alive() {
        return process.isAlive();
    }

    @Override
    public void close() {
        process.destroy();
        try {
            if (!process.waitFor(30, TimeUnit.SECONDS)) {
                kill();
            }
        } catch (InterruptedException e) {
            kill();
        }
    }
}
