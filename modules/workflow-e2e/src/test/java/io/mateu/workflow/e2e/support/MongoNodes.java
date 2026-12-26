package io.mateu.workflow.e2e.support;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.domain.aggregates.Process;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.ProcessCreationRequested;
import io.mateu.workflow.infra.in.async.processupstreamevent.ProcessUpstreamEventCommand;
import io.mateu.workflow.infra.in.async.processupstreamevent.ProcessUpstreamEventUseCase;
import org.bson.Document;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.containers.GenericContainer;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Several engine nodes on one real MongoDB, whose faults are the server's own ({@code failCommand}): the server closes
 * the connection of the command named, as a network cut or a restart does. {@code -Dmongo.nodes.uri} uses a running one.
 */
public final class MongoNodes {

    private static String uri;
    private static MongoClient client;

    private MongoNodes() {
    }

    public static synchronized String uri() {
        if (uri == null) {
            uri = System.getProperty("mongo.nodes.uri", "");
            if (uri.isBlank()) {
                var container = new GenericContainer<>("mongo:8.0").withExposedPorts(27017)
                        .withCommand("--setParameter", "enableTestCommands=1");
                container.start();
                uri = "mongodb://" + container.getHost() + ":" + container.getMappedPort(27017);
            }
            client = MongoClients.create(uri);
        }
        return uri;
    }

    public static String freshDatabase() {
        uri();
        struckBefore = off();
        return "nodes_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    public static MongoDatabase database(String name) {
        uri();
        return client.getDatabase(name);
    }

    /** A node named {@code name} (its driver's appName, so a fault can be its alone); {@code extra}: more properties. */
    public static ConfigurableApplicationContext node(String name, String database, Class<?> more, String... extra) {
        var separator = uri().contains("?") ? "&" : "?";
        var base = uri().contains("?") ? uri().replace("/?", "/" + database + "?") : uri() + "/" + database;
        var args = new ArrayList<>(List.of("--workflow.persistence=mongo",
                "--spring.mongodb.uri=" + base + separator + "appName=" + name,
                "--spring.mongodb.database=" + database,
                "--spring.main.web-application-type=none"));
        args.addAll(List.of(extra));
        var sources = more == null ? new Class<?>[]{E2eTestApplication.class, E2eConfig.class}
                : new Class<?>[]{E2eTestApplication.class, E2eConfig.class, more};
        return new SpringApplicationBuilder(sources).web(WebApplicationType.NONE).run(args.toArray(String[]::new));
    }

    /** The next {@code times} {@code command}s of {@code node} on {@code collection} find their connection closed. */
    public static void cut(String node, String database, String collection, int times, String... command) {
        struckBefore = off(); // the server counts since it started
        client.getDatabase("admin").runCommand(new Document("configureFailPoint", "failCommand")
                .append("mode", new Document("times", times * triesPerWrite()))
                .append("data", new Document("failCommands", List.of(command)).append("closeConnection", true)
                        .append("namespace", database + "." + collection).append("appName", node)));
    }

    /** Ends the fault; how many times it struck. */
    public static int mend() {
        var struck = off() - struckBefore;
        struckBefore += struck;
        return struck / triesPerWrite();
    }

    /** A replica set has the driver repeat a write once: a cut that lasts is two. */
    private static int triesPerWrite() {
        return client.getDatabase("admin").runCommand(new Document("hello", 1)).containsKey("setName") ? 2 : 1;
    }

    private static int struckBefore;

    private static int off() {
        var was = client.getDatabase("admin").runCommand(new Document("configureFailPoint", "failCommand").append("mode", "off"));
        return ((Number) was.get("count")).intValue();
    }

    public static void start(ConfigurableApplicationContext node, String definition, String key, Variable... variables) {
        node.getBean(ProcessUpstreamEventUseCase.class).handle(new ProcessUpstreamEventCommand(
                new ProcessCreationRequested(definition, key, List.of(variables))));
    }

    public static Process process(ConfigurableApplicationContext node, String key) {
        return node.getBean(ProcessRepository.class).findByBusinessKey(key).orElseThrow();
    }

    public static StepExecution step(ConfigurableApplicationContext node, String key, String stepId) {
        return node.getBean(StepExecutionRepository.class).findByProcessId(process(node, key).id()).stream()
                .filter(s -> stepId.equals(s.getStepId())).findFirst().orElseThrow();
    }

    public static TestWorker worker(ConfigurableApplicationContext node) {
        return node.getBean(TestWorker.class);
    }

    /**
     * A node in a JVM of its own that starts one process and is killed ({@code halt}, as kill -9) by the worker of
     * {@code dieIn}, before that worker does anything. Returns once it is dead.
     */
    public static void nodeKilledIn(String database, String definition, String key, String dieIn) throws Exception {
        var classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        var log = java.nio.file.Files.createTempFile("mongo-node", ".log").toFile();
        var dead = new ProcessBuilder(java.nio.file.Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Dmongo.nodes.uri=" + uri(), "-cp", classpath, Doomed.class.getName(), database, definition, key, dieIn)
                .redirectErrorStream(true).redirectOutput(log).start();
        if (!dead.waitFor(90, java.util.concurrent.TimeUnit.SECONDS) || dead.exitValue() != 9) {
            dead.destroyForcibly();
            throw new IllegalStateException("the node did not die where it should: " + java.nio.file.Files.readString(log.toPath()));
        }
        log.delete();
    }

    public static final class Doomed {
        public static void main(String[] args) {
            var node = node("doomed", args[0], null);
            worker(node).on(args[3], (request, callback, invocation) -> Runtime.getRuntime().halt(9));
            start(node, args[1], args[2]);
            Runtime.getRuntime().halt(1);
        }
    }
}
