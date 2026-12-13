package io.mateu.workflow.codegen;

import com.fasterxml.jackson.databind.JsonNode;
import io.mateu.workflow.codegen.GeneratedProject.GeneratedProjectFile;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Generates a whole worker project for one task contract, for any {@link WorkerTarget}: the typed input and
 * output, the handler interface, the wiring that serves it, a starter handler, a test, a README and the
 * build file. The single source of worker templates for the IDEs, the Maven goal and the console (decision
 * 16), like {@link ProjectGenerator} is for task modules.
 *
 * <p>Files are of two kinds. <b>Generated</b> files are derived from the contract and are rewritten on every
 * regeneration. <b>Starter</b> files ({@link GeneratedProjectFile#starter()}) — the handler, its test, the
 * build file — belong to the developer once written: a tool writes them only when they do not exist yet.
 *
 * <p>Pure and deterministic: same spec, same bytes.
 */
public final class WorkerGenerator {

    static final String JACKSON_VERSION = "2.22.4";
    static final String KAFKA_VERSION = "4.2.2";
    static final String JUNIT_VERSION = "5.14.5";
    static final String QUARKUS_VERSION = "3.40.2";
    static final String MICRONAUT_VERSION = "4.10.26";
    static final String EXEC_PLUGIN_VERSION = "3.5.1";
    static final String SUREFIRE_VERSION = "3.5.4";

    public GeneratedProject generate(WorkerSpec spec) {
        var files = switch (spec.target()) {
            case SPRING_MODULE, SPRING_SERVICE -> spring(spec);
            case JAVA_HTTP, QUARKUS, MICRONAUT, JAVA_KAFKA -> plainJava(spec);
            case JAVA_EMBEDDED -> embedded(spec);
            case PYTHON -> new PythonWorkerSources(spec).files();
            case TYPESCRIPT -> new TypeScriptWorkerSources(spec).files();
        };
        return new GeneratedProject(files);
    }

    // ---------------------------------------------------------------------------------- Spring

    private List<GeneratedProjectFile> spring(WorkerSpec spec) {
        var service = spec.target() == WorkerTarget.SPRING_SERVICE;
        var projectSpec = new ProjectSpec(service ? ProjectSpec.Variant.TASK_SERVICE : ProjectSpec.Variant.TASK_MODULE,
                spec.groupIdOrDefault(), spec.artifactIdOrDefault(), "0.1.0-SNAPSHOT", spec.ecVersionOrDefault(),
                null, null, null, spec.group(), null, spec.basePackageOrDefault(), List.of(spec.contract()),
                service, service);
        var files = new ArrayList<GeneratedProjectFile>();
        for (var file : new ProjectGenerator().generate(projectSpec).files()) {
            switch (file.path()) {
                case "pom.xml" -> files.add(starter("pom.xml", withTestKit(file.content())));
                case "README.md" -> files.add(new GeneratedProjectFile("README.md",
                        file.content() + springReadmeTail(spec, service)));
                default -> files.add(file);
            }
        }
        files.add(contractFile(spec, "src/main/resources/tasks/"));
        var j = new JavaNames(spec);
        var implPkg = spec.basePackageOrDefault() + ".impl";
        files.add(starter(javaPath(implPkg, j.handler), springHandler(spec, j, implPkg)));
        if (spec.workflowSource() != null) {
            files.add(new GeneratedProjectFile("src/test/resources/workflows/" + spec.workflowFile(), spec.workflowSource()));
            files.add(starter(testPath(implPkg, j.handler + "WorkflowTest"), springWorkflowTest(spec, j, implPkg, service)));
        } else {
            files.add(starter(testPath(implPkg, j.handler + "Test"), """
                    package %1$s;

                    import static org.assertj.core.api.Assertions.assertThat;

                    import org.junit.jupiter.api.Test;

                    /**
                     * The handler on its own. Put a workflow that uses task %2$s under src/test/resources/workflows and
                     * run it with @EventConductorTest (workflow-test) to test it inside the engine.
                     */
                    class %3$sTest {

                        @Test
                        void serves_the_task() throws Exception {
                            var output = new %3$s().handle(%4$s, null);

                            assertThat(output)%5$s;
                        }
                    }
                    """.formatted(implPkg, j.ref, j.handler, j.sampleInputRecord(), j.recordAssertion())));
        }
        return files;
    }

    private static String withTestKit(String pom) {
        var dependencies = """
                    <dependencies>
                        <!-- Runs the workflows under src/test/resources/workflows in memory, with this handler answering its task. -->
                        <dependency>
                            <groupId>io.mateu.workflow</groupId>
                            <artifactId>workflow-test</artifactId>
                            <version>${ec.version}</version>
                            <scope>test</scope>
                        </dependency>
                        <!-- Dispatches the test engine's tasks to the registered handlers, in the test's JVM. -->
                        <dependency>
                            <groupId>io.mateu.workflow</groupId>
                            <artifactId>worker-embedded</artifactId>
                            <version>${ec.version}</version>
                            <scope>test</scope>
                        </dependency>
                    </dependencies>
                </project>
                """;
        return pom.replace("</project>\n", dependencies);
    }

    private static String springHandler(WorkerSpec spec, JavaNames j, String pkg) {
        return "package " + pkg + ";\n\n"
                + sortImports(j.typeImports() + "import io.mateu.workflow.worker.api.TaskContext;\n"
                        + "import org.springframework.stereotype.Component;\n") + "\n"
                + "/** Serves task " + j.ref + ". Your code: the generated interface and records are rebuilt from the contract. */\n"
                + "@Component\n"
                + "public class " + j.handler + " implements " + j.task + " {\n\n"
                + "    @Override\n"
                + "    public " + j.outputType() + " handle(" + j.inputType() + " input, TaskContext context) {\n"
                + j.starterBody("        ") + "\n"
                + "    }\n"
                + "}\n";
    }

    private static String springWorkflowTest(WorkerSpec spec, JavaNames j, String pkg, boolean service) {
        // The service's Kafka worker has no broker in a test: the in-memory engine calls the handler in-process.
        var annotation = service
                ? "@EventConductorTest(classes = {WorkflowTestApplication.class, " + j.handler + ".class},\n"
                        + "        properties = \"spring.autoconfigure.exclude=io.mateu.workflow.worker.kafka.WorkerKafkaAutoConfiguration\")"
                : "@EventConductorTest(classes = {WorkflowTestApplication.class, " + j.handler + ".class})";
        return """
                package %s;

                import static io.mateu.workflow.test.WorkflowAssertions.assertThat;

                import io.mateu.workflow.test.EventConductorTest;
                import io.mateu.workflow.test.WorkflowTestApplication;
                import io.mateu.workflow.test.WorkflowTestRuntime;
                import java.util.Map;
                import org.junit.jupiter.api.Test;

                /**
                 * Runs the workflow under src/test/resources/workflows in memory, with {@link %s} answering task
                 * %s for real (no mock): the engine binds the step's input to the generated record and maps
                 * the handler's output back onto the process.
                 */
                %s
                class %sWorkflowTest {

                    @Test
                    void the_workflow_completes_with_the_handlers_output(WorkflowTestRuntime runtime) {
                        var process = runtime.start("%s", "T-1", Map.ofEntries(%s));

                        assertThat(process).isCompleted();
                    }
                }
                """.formatted(pkg, j.handler, j.ref, annotation, j.handler, workflowId(spec), j.sampleStartVariables());
    }

    private static String springReadmeTail(WorkerSpec spec, boolean service) {
        return "\n## Your code\n\n"
                + "`src/main/java/" + (spec.basePackageOrDefault() + ".impl").replace('.', '/') + "/"
                + new JavaNames(spec).handler + ".java` implements the generated interface. Build with `mvn verify`: "
                + "the interface and records are generated from `src/main/resources/tasks/" + spec.contractFileName()
                + "`" + (spec.workflowSource() != null
                ? ", and the test runs `src/test/resources/workflows/" + spec.workflowFile() + "` in memory with your handler answering the task.\n"
                : ".\n")
                + (service
                ? "\nRun it next to an engine in Kafka mode: `KAFKA_BROKERS=localhost:9092 ./mvnw spring-boot:run`.\n"
                : "\nAdd this module as a dependency of any Spring Boot service that embeds the engine or runs the Kafka worker.\n");
    }

    // ---------------------------------------------------------------------------------- plain Java

    private List<GeneratedProjectFile> plainJava(WorkerSpec spec) {
        var j = new JavaNames(spec);
        var files = new ArrayList<GeneratedProjectFile>();
        files.add(starter("pom.xml", plainPom(spec)));
        files.add(new GeneratedProjectFile("README.md", plainReadme(spec, j)));
        files.add(starter(".gitignore", "target/\n.idea/\n*.iml\n"));
        files.add(contractFile(spec, "src/main/resources/tasks/"));
        if (spec.workflowSource() != null) {
            files.add(new GeneratedProjectFile("workflows/" + spec.workflowFile(), spec.workflowSource()));
        }
        files.addAll(plainTypes(spec, j));
        files.add(new GeneratedProjectFile(javaPath(j.genPkg, "TaskFailure"), template("java/TaskFailure.java", j.genPkg)));
        if (spec.target() == WorkerTarget.JAVA_KAFKA) {
            files.add(new GeneratedProjectFile(javaPath(j.genPkg, "EventConductorKafkaWorker"),
                    template("java/EventConductorKafkaWorker.java", j.genPkg)));
        } else {
            files.add(new GeneratedProjectFile(javaPath(j.genPkg, "EventConductorHttpWorker"),
                    template("java/EventConductorHttpWorker.java", j.genPkg)));
        }
        switch (spec.target()) {
            case JAVA_HTTP -> {
                files.add(new GeneratedProjectFile(javaPath(j.genPkg, j.pascal + "WorkerMain"), httpMain(j)));
                files.add(starter(javaPath(j.pkg, j.handler), plainHandler(j, "", "")));
                files.add(starter(testPath(j.pkg, j.handler + "Test"), plainHandlerTest(j, "", "")));
            }
            case JAVA_KAFKA -> {
                files.add(new GeneratedProjectFile(javaPath(j.genPkg, j.pascal + "WorkerMain"), kafkaMain(j)));
                files.add(starter(javaPath(j.pkg, j.handler), plainHandler(j, "", "")));
                files.add(starter(testPath(j.pkg, j.handler + "Test"), kafkaTest(j)));
            }
            case QUARKUS -> {
                files.add(new GeneratedProjectFile(javaPath(j.genPkg, j.pascal + "WorkerStartup"), quarkusStartup(j)));
                files.add(starter("src/main/resources/application.properties", quarkusProperties(spec)));
                files.add(starter(javaPath(j.pkg, j.handler),
                        plainHandler(j, "import jakarta.enterprise.context.ApplicationScoped;\n", "@ApplicationScoped\n")));
                files.add(starter(testPath(j.pkg, j.handler + "Test"), plainHandlerTest(j,
                        "import io.quarkus.test.junit.QuarkusTest;\nimport jakarta.inject.Inject;\n", "@QuarkusTest\n")));
            }
            case MICRONAUT -> {
                files.add(new GeneratedProjectFile(javaPath(j.genPkg, j.pascal + "WorkerStartup"), micronautStartup(j)));
                files.add(new GeneratedProjectFile(javaPath(j.genPkg, "Application"), micronautApplication(j)));
                files.add(starter("src/main/resources/application.properties", micronautProperties(spec)));
                files.add(starter("src/test/resources/application-test.properties",
                        "# Tests start the context without polling the engine.\neventconductor.worker.enabled=false\n"));
                files.add(starter(javaPath(j.pkg, j.handler),
                        plainHandler(j, "import jakarta.inject.Singleton;\n", "@Singleton\n")));
                files.add(starter(testPath(j.pkg, j.handler + "Test"), plainHandlerTest(j,
                        "import io.micronaut.test.extensions.junit5.annotation.MicronautTest;\nimport jakarta.inject.Inject;\n",
                        "@MicronautTest\n")));
            }
            default -> throw new IllegalStateException(spec.target().name());
        }
        return files;
    }

    /** Input and output records, the handler interface with its business errors, and the variable binding. */
    private List<GeneratedProjectFile> plainTypes(WorkerSpec spec, JavaNames j) {
        var sources = new TaskSourceGenerator(j.genPkg);
        var files = new ArrayList<GeneratedProjectFile>();
        var contract = spec.contract();
        if (j.hasInput) {
            files.add(java(sources.record(j.genPkg, j.input, contract.get("input"), "Input of task " + j.ref + ".")));
        }
        if (j.hasOutput) {
            files.add(java(sources.record(j.genPkg, j.output, contract.get("output"), "Output of task " + j.ref + ".")));
        }
        files.add(new GeneratedProjectFile(javaPath(j.genPkg, j.task), plainTaskInterface(spec, j)));
        files.add(new GeneratedProjectFile(javaPath(j.genPkg, j.binding), binding(spec, j)));
        return files;
    }

    private static String plainTaskInterface(WorkerSpec spec, JavaNames j) {
        var errors = new StringBuilder();
        for (var error : errors(spec.contract())) {
            var code = error.get("code").asText();
            var name = Names.pascal(code);
            var description = error.hasNonNull("description") ? " " + error.get("description").asText() : "";
            var literal = "\"" + TaskSourceGenerator.escape(code) + "\"";
            errors.append("\n    /** Business error ").append(code).append('.').append(description).append(" */\n")
                    .append("    final class ").append(name).append(" extends TaskFailure {\n")
                    .append("        public ").append(name).append("() { super(").append(literal).append("); }\n")
                    .append("        public ").append(name).append("(String reason) { super(").append(literal).append(", reason); }\n")
                    .append("    }\n");
        }
        var description = spec.contract().hasNonNull("description") ? " " + spec.contract().get("description").asText() : "";
        return HEADER + "package " + j.genPkg + ";\n\n"
                + "/** Task " + j.ref + "." + description + " Implement it; the generated wiring serves it. Generated — do not edit. */\n"
                + "public interface " + j.task + " {\n\n"
                + "    String ID = \"" + TaskSourceGenerator.escape(spec.id()) + "\";\n"
                + "    int VERSION = " + spec.version() + ";\n"
                + "    /** The contract's default topic: where the engine sends the task unless the step names another. */\n"
                + "    String TOPIC = \"" + TaskSourceGenerator.escape(spec.topic()) + "\";\n\n"
                + "    " + j.outputType() + " handle(" + j.inputType() + " input) throws Exception;\n"
                + errors
                + "}\n";
    }

    private static String binding(WorkerSpec spec, JavaNames j) {
        var input = spec.contract().get("input");
        var declared = new ArrayList<String>();
        var raw = new ArrayList<String>();
        var required = new ArrayList<String>();
        if (j.hasInput) {
            input.fields().forEachRemaining(e -> {
                var literal = "\"" + TaskSourceGenerator.escape(e.getKey()) + "\"";
                declared.add(literal);
                var type = e.getValue().path("type").asText();
                if (type.equals("string") || type.equals("date") || type.equals("datetime")) {
                    raw.add(literal);
                }
                if (e.getValue().path("required").asBoolean(false)) {
                    required.add(literal);
                }
            });
        }
        var inputMethod = j.hasInput ? """

                    /** Binds the variables the engine sent to the input record. */
                    public static %1$s input(Map<String, String> variables) {
                        var node = MAPPER.createObjectNode();
                        for (var name : REQUIRED) {
                            if (variables.get(name) == null) {
                                throw new TaskFailure("MISSING_INPUT", "the task input '" + name + "' is missing", false);
                            }
                        }
                        variables.forEach((name, value) -> {
                            if (value == null || !DECLARED.contains(name)) {
                                return;
                            }
                            if (RAW.contains(name)) {
                                node.put(name, value);
                                return;
                            }
                            try {
                                var parsed = MAPPER.readTree(value);
                                if (parsed == null || parsed.isMissingNode()) {
                                    node.put(name, value);
                                } else {
                                    node.set(name, parsed);
                                }
                            } catch (Exception notJson) {
                                node.put(name, value);
                            }
                        });
                        try {
                            return MAPPER.treeToValue(node, %1$s.class);
                        } catch (Exception e) {
                            throw new TaskFailure("INVALID_INPUT", "could not read the task input: " + e.getMessage(), false);
                        }
                    }
                """.formatted(j.input) : "";
        var outputMethod = j.hasOutput ? """

                    /** The output record as the engine stores variables: text as it is, everything else as JSON. */
                    public static Map<String, String> output(%s output) {
                        var result = new LinkedHashMap<String, String>();
                        if (output == null) {
                            return result;
                        }
                        Map<String, Object> map = MAPPER.convertValue(output, new TypeReference<LinkedHashMap<String, Object>>() { });
                        map.forEach((name, value) -> {
                            if (value == null) {
                                return;
                            }
                            try {
                                result.put(name, value instanceof String s ? s : MAPPER.writeValueAsString(value));
                            } catch (Exception e) {
                                result.put(name, String.valueOf(value));
                            }
                        });
                        return result;
                    }
                """.formatted(j.output) : "";
        var serve = "        " + (j.hasOutput ? "return output(" : "")
                + "handler.handle(" + (j.hasInput ? "input(variables)" : "null") + ")"
                + (j.hasOutput ? ");\n" : ";\n        return Map.of();\n");
        return HEADER + "package " + j.genPkg + ";\n\n"
                + "import com.fasterxml.jackson.core.type.TypeReference;\n"
                + "import com.fasterxml.jackson.databind.DeserializationFeature;\n"
                + "import com.fasterxml.jackson.databind.ObjectMapper;\n"
                + "import com.fasterxml.jackson.databind.SerializationFeature;\n"
                + "import com.fasterxml.jackson.databind.json.JsonMapper;\n"
                + "import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;\n"
                + "import java.util.LinkedHashMap;\n"
                + "import java.util.Map;\n"
                + "import java.util.Set;\n\n"
                + "/**\n"
                + " * Binds task " + j.ref + " to the engine's variables, as the reference runtime does: an input declared\n"
                + " * string, date or datetime is taken as the raw text; any other is read as JSON. Generated — do not edit.\n"
                + " */\n"
                + "public final class " + j.binding + " {\n\n"
                + "    private static final ObjectMapper MAPPER = JsonMapper.builder()\n"
                + "            .addModule(new JavaTimeModule())\n"
                + "            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)\n"
                + "            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)\n"
                + "            .build();\n"
                + "    private static final Set<String> DECLARED = Set.of(" + String.join(", ", declared) + ");\n"
                + "    private static final Set<String> RAW = Set.of(" + String.join(", ", raw) + ");\n"
                + "    private static final Set<String> REQUIRED = Set.of(" + String.join(", ", required) + ");\n\n"
                + "    private " + j.binding + "() {\n    }\n"
                + "\n    /** Runs one task: binds the variables, calls the handler, writes its output back as variables. */\n"
                + "    public static Map<String, String> serve(" + j.task + " handler, Map<String, String> variables) throws Exception {\n"
                + serve
                + "    }\n"
                + inputMethod
                + outputMethod
                + "}\n";
    }

    private static String httpMain(JavaNames j) {
        return HEADER + """
                package %1$s;

                /**
                 * Serves task %2$s over the engine's HTTP worker API with {@link %3$s.%4$s}. Configured by the
                 * environment: EC_URL (default http://localhost:8080), EC_API_KEY, EC_TOPIC (default the contract's),
                 * EC_CONCURRENCY (default 4). Generated — do not edit.
                 */
                public final class %5$sWorkerMain {

                    private %5$sWorkerMain() {
                    }

                    public static void main(String[] args) throws Exception {
                        %6$s handler = new %3$s.%4$s();
                        var worker = new EventConductorHttpWorker(
                                env("EC_URL", "http://localhost:8080"),
                                System.getenv("EC_API_KEY"),
                                env("EC_TOPIC", %6$s.TOPIC),
                                Integer.parseInt(env("EC_CONCURRENCY", "4")),
                                variables -> %7$s.serve(handler, variables));
                        Runtime.getRuntime().addShutdownHook(new Thread(worker::close));
                        worker.run();
                    }

                    private static String env(String name, String fallback) {
                        var value = System.getenv(name);
                        return value == null || value.isBlank() ? fallback : value;
                    }
                }
                """.formatted(j.genPkg, j.ref, j.pkg, j.handler, j.pascal, j.task, j.binding);
    }

    private static String kafkaMain(JavaNames j) {
        return HEADER + """
                package %1$s;

                /**
                 * Serves task %2$s on the engine's Kafka protocol with {@link %3$s.%4$s}. Configured by the
                 * environment: KAFKA_BROKERS (default localhost:9092), EC_TASK_TOPIC (default the contract's topic),
                 * EC_REPLY_TOPIC (default upstream), EC_GROUP_ID (default %8$s). Generated — do not edit.
                 */
                public final class %5$sWorkerMain {

                    private %5$sWorkerMain() {
                    }

                    public static void main(String[] args) {
                        %6$s handler = new %3$s.%4$s();
                        var worker = EventConductorKafkaWorker.connect(
                                env("KAFKA_BROKERS", "localhost:9092"),
                                env("EC_GROUP_ID", "%8$s"),
                                env("EC_TASK_TOPIC", %6$s.TOPIC),
                                env("EC_REPLY_TOPIC", "upstream"),
                                %6$s.ID, %6$s.VERSION,
                                variables -> %7$s.serve(handler, variables));
                        Runtime.getRuntime().addShutdownHook(new Thread(worker::close));
                        worker.run();
                    }

                    private static String env(String name, String fallback) {
                        var value = System.getenv(name);
                        return value == null || value.isBlank() ? fallback : value;
                    }
                }
                """.formatted(j.genPkg, j.ref, j.pkg, j.handler, j.pascal, j.task, j.binding, j.artifactId);
    }

    private static String quarkusStartup(JavaNames j) {
        return HEADER + """
                package %1$s;

                import io.quarkus.runtime.ShutdownEvent;
                import io.quarkus.runtime.StartupEvent;
                import jakarta.enterprise.context.ApplicationScoped;
                import jakarta.enterprise.event.Observes;
                import jakarta.inject.Inject;
                import java.util.Optional;
                import org.eclipse.microprofile.config.inject.ConfigProperty;

                /**
                 * Starts serving task %2$s when the application starts, with the CDI bean that implements
                 * {@link %3$s}, over the engine's HTTP worker API (no Kafka, no Quarkus extension). Configured with
                 * eventconductor.url, eventconductor.api-key, eventconductor.worker.topic, .concurrency and .enabled.
                 * Generated — do not edit.
                 */
                @ApplicationScoped
                public class %4$sWorkerStartup {

                    @Inject
                    %3$s handler;

                    @ConfigProperty(name = "eventconductor.url", defaultValue = "http://localhost:8080")
                    String url;

                    @ConfigProperty(name = "eventconductor.api-key")
                    Optional<String> apiKey;

                    @ConfigProperty(name = "eventconductor.worker.topic", defaultValue = %3$s.TOPIC)
                    String topic;

                    @ConfigProperty(name = "eventconductor.worker.concurrency", defaultValue = "4")
                    int concurrency;

                    @ConfigProperty(name = "eventconductor.worker.enabled", defaultValue = "true")
                    boolean enabled;

                    private EventConductorHttpWorker worker;

                    void onStart(@Observes StartupEvent event) {
                        if (!enabled) {
                            return;
                        }
                        worker = new EventConductorHttpWorker(url, apiKey.orElse(null), topic, concurrency,
                                variables -> %5$s.serve(handler, variables));
                        worker.start();
                    }

                    void onStop(@Observes ShutdownEvent event) {
                        if (worker != null) {
                            worker.close();
                        }
                    }
                }
                """.formatted(j.genPkg, j.ref, j.task, j.pascal, j.binding);
    }

    private static String quarkusProperties(WorkerSpec spec) {
        return """
                # The engine this worker serves; EVENTCONDUCTOR_URL / EVENTCONDUCTOR_API_KEY override them.
                eventconductor.url=http://localhost:8080
                # eventconductor.api-key=
                # eventconductor.worker.topic=%s
                # eventconductor.worker.concurrency=4
                quarkus.banner.enabled=false
                # Tests start the application without polling the engine.
                %%test.eventconductor.worker.enabled=false
                """.formatted(spec.topic());
    }

    private static String micronautStartup(JavaNames j) {
        return HEADER + """
                package %1$s;

                import io.micronaut.context.annotation.Requires;
                import io.micronaut.context.annotation.Value;
                import io.micronaut.context.event.ApplicationEventListener;
                import io.micronaut.context.event.StartupEvent;
                import io.micronaut.core.annotation.Nullable;
                import jakarta.annotation.PreDestroy;
                import jakarta.inject.Singleton;

                /**
                 * Starts serving task %2$s when the context starts, with the bean that implements {@link %3$s},
                 * over the engine's HTTP worker API (no Kafka). Configured with eventconductor.url,
                 * eventconductor.api-key, eventconductor.worker.topic, .concurrency and .enabled. Generated — do not edit.
                 */
                @Singleton
                @Requires(property = "eventconductor.worker.enabled", notEquals = "false")
                public class %4$sWorkerStartup implements ApplicationEventListener<StartupEvent> {

                    private final %3$s handler;
                    private final String url;
                    private final String apiKey;
                    private final String topic;
                    private final int concurrency;
                    private EventConductorHttpWorker worker;

                    public %4$sWorkerStartup(%3$s handler,
                                             @Value("${eventconductor.url:`http://localhost:8080`}") String url,
                                             @Nullable @Value("${eventconductor.api-key:}") String apiKey,
                                             @Value("${eventconductor.worker.topic:" + %3$s.TOPIC + "}") String topic,
                                             @Value("${eventconductor.worker.concurrency:4}") int concurrency) {
                        this.handler = handler;
                        this.url = url;
                        this.apiKey = apiKey;
                        this.topic = topic;
                        this.concurrency = concurrency;
                    }

                    @Override
                    public void onApplicationEvent(StartupEvent event) {
                        worker = new EventConductorHttpWorker(url, apiKey, topic, concurrency,
                                variables -> %5$s.serve(handler, variables));
                        worker.start();
                    }

                    @PreDestroy
                    void stop() {
                        if (worker != null) {
                            worker.close();
                        }
                    }
                }
                """.formatted(j.genPkg, j.ref, j.task, j.pascal, j.binding);
    }

    private static String micronautApplication(JavaNames j) {
        return HEADER + """
                package %s;

                import io.micronaut.runtime.Micronaut;

                /** Starts the context; the worker keeps the JVM alive until it is stopped. Generated — do not edit. */
                public final class Application {

                    private Application() {
                    }

                    public static void main(String[] args) {
                        Micronaut.run(Application.class, args);
                    }
                }
                """.formatted(j.genPkg);
    }

    private static String micronautProperties(WorkerSpec spec) {
        return """
                micronaut.application.name=%s
                # The engine this worker serves; EVENTCONDUCTOR_URL / EVENTCONDUCTOR_API_KEY override them.
                eventconductor.url=http://localhost:8080
                # eventconductor.api-key=
                # eventconductor.worker.topic=%s
                # eventconductor.worker.concurrency=4
                """.formatted(spec.artifactIdOrDefault(), spec.topic());
    }

    private static String plainHandler(JavaNames j, String imports, String annotation) {
        var typeImports = new StringBuilder();
        typeImports.append("import ").append(j.genPkg).append('.').append(j.task).append(";\n");
        if (j.hasInput) {
            typeImports.append("import ").append(j.genPkg).append('.').append(j.input).append(";\n");
        }
        if (j.hasOutput) {
            typeImports.append("import ").append(j.genPkg).append('.').append(j.output).append(";\n");
        }
        var allImports = sortImports(imports + typeImports);
        return "package " + j.pkg + ";\n\n" + allImports + "\n"
                + "/** Serves task " + j.ref + ". Your code: the types in ." + "generated are rebuilt from the contract. */\n"
                + annotation
                + "public class " + j.handler + " implements " + j.task + " {\n\n"
                + "    @Override\n"
                + "    public " + j.outputType() + " handle(" + j.inputType() + " input) {\n"
                + j.starterBody("        ") + "\n"
                + "    }\n"
                + "}\n";
    }

    private static String plainHandlerTest(JavaNames j, String imports, String annotation) {
        var injected = !annotation.isEmpty();
        var allImports = sortImports(imports
                + "import " + j.genPkg + "." + j.binding + ";\n"
                + "import " + j.genPkg + "." + j.task + ";\n"
                + "import java.util.Map;\n"
                + "import org.junit.jupiter.api.Test;\n");
        return "package " + j.pkg + ";\n\n"
                + "import static org.assertj.core.api.Assertions.assertThat;\n\n"
                + allImports + "\n"
                + "/** The handler, through the generated binding: the variables as the engine sends them, in; variables, out. */\n"
                + annotation
                + "class " + j.handler + "Test {\n\n"
                + (injected ? "    @Inject\n    " + j.task + " handler;\n\n" : "    private final " + j.task + " handler = new " + j.handler + "();\n\n")
                + "    @Test\n"
                + "    void serves_the_task() throws Exception {\n"
                + "        Map<String, String> output = " + j.binding + ".serve(handler, Map.ofEntries(" + j.sampleVariables() + "));\n\n"
                + "        assertThat(output)" + j.outputAssertion() + ";\n"
                + "    }\n"
                + "}\n";
    }

    private static String kafkaTest(JavaNames j) {
        return """
                package %1$s;

                import static org.assertj.core.api.Assertions.assertThat;

                import com.fasterxml.jackson.databind.ObjectMapper;
                import %2$s.EventConductorKafkaWorker;
                import %2$s.%3$s;
                import %2$s.%4$s;
                import java.time.Duration;
                import java.util.List;
                import java.util.Map;
                import java.util.concurrent.atomic.AtomicInteger;
                import org.apache.kafka.clients.consumer.ConsumerRecord;
                import org.apache.kafka.clients.consumer.MockConsumer;
                import org.apache.kafka.clients.producer.MockProducer;
                import org.apache.kafka.common.TopicPartition;
                import org.apache.kafka.common.serialization.StringSerializer;
                import org.junit.jupiter.api.Test;

                /** The worker on the Kafka protocol, with kafka-clients' mock consumer and producer: no broker needed. */
                class %5$sTest {

                    private static final ObjectMapper JSON = new ObjectMapper();
                    private static final String TOPIC = %4$s.TOPIC;
                    private static final Map<String, String> VARIABLES = Map.ofEntries(%6$s);
                    private final TopicPartition partition = new TopicPartition(TOPIC, 0);
                    private final MockConsumer<String, String> consumer = new MockConsumer<>("earliest");
                    private final AtomicInteger runs = new AtomicInteger();

                    @Test
                    void serves_the_task_and_replies_upstream_keyed_by_process() {
                        var producer = new MockProducer<>(true, null, new StringSerializer(), new StringSerializer());
                        var worker = worker(producer);
                        deliver(0, "exec-1", 1);

                        worker.pollOnce(Duration.ofMillis(10));

                        assertThat(producer.history()).singleElement().satisfies(reply -> {
                            assertThat(reply.topic()).isEqualTo("upstream");
                            assertThat(reply.key()).isEqualTo("process-1");
                            assertThat(reply.value()).contains("\\"type\\":\\"task-status-changed\\"", "\\"status\\":\\"COMPLETED\\"",
                                    "\\"attempt\\":1");
                        });
                        assertThat(consumer.committed(java.util.Set.of(partition)).get(partition).offset()).isEqualTo(1);
                    }

                    @Test
                    void a_redelivered_task_gets_the_same_reply_without_running_again() {
                        var producer = new MockProducer<>(true, null, new StringSerializer(), new StringSerializer());
                        var worker = worker(producer);
                        deliver(0, "exec-1", 1);
                        deliver(1, "exec-1", 1);

                        worker.pollOnce(Duration.ofMillis(10));

                        assertThat(runs).hasValue(1);
                        assertThat(producer.history()).hasSize(2);
                        assertThat(producer.history().get(1).value()).isEqualTo(producer.history().get(0).value());
                    }

                    @Test
                    void a_reply_the_broker_refuses_leaves_the_task_uncommitted() {
                        var producer = new MockProducer<>(false, null, new StringSerializer(), new StringSerializer());
                        var refuser = new Thread(() -> {
                            while (!Thread.currentThread().isInterrupted()) {
                                if (!producer.errorNext(new org.apache.kafka.common.errors.TimeoutException("broker down"))) {
                                    Thread.onSpinWait();
                                }
                            }
                        });
                        refuser.start();
                        try {
                            var worker = worker(producer);
                            deliver(0, "exec-1", 1);

                            worker.pollOnce(Duration.ofMillis(10));

                            assertThat(consumer.committed(java.util.Set.of(partition)).get(partition)).isNull();
                            assertThat(consumer.position(partition)).isZero();
                        } finally {
                            refuser.interrupt();
                        }
                    }

                    private EventConductorKafkaWorker worker(MockProducer<String, String> producer) {
                        var handler = new %5$s();
                        consumer.assign(List.of(partition));
                        consumer.updateBeginningOffsets(Map.of(partition, 0L));
                        return new EventConductorKafkaWorker(consumer, producer, TOPIC, "upstream", %4$s.ID, %4$s.VERSION,
                                variables -> {
                                    runs.incrementAndGet();
                                    return %3$s.serve(handler, variables);
                                });
                    }

                    /** A task-execution-requested as the engine publishes it, with the variables as strings. */
                    private void deliver(long offset, String executionId, int attempt) {
                        var event = JSON.createObjectNode()
                                .put("type", "task-execution-requested")
                                .put("taskExecutionId", executionId)
                                .put("processId", "process-1")
                                .put("stepId", "step")
                                .put("taskId", %4$s.ID + "@" + %4$s.VERSION)
                                .put("attempt", attempt);
                        var variables = event.putArray("variables");
                        VARIABLES.forEach((name, value) -> variables.addObject().put("name", name).put("value", value));
                        consumer.addRecord(new ConsumerRecord<>(TOPIC, 0, offset, "process-1", event.toString()));
                    }
                }
                """.formatted(j.pkg, j.genPkg, j.binding, j.task, j.handler, j.sampleVariables());
    }

    private static String plainPom(WorkerSpec spec) {
        var j = new JavaNames(spec);
        return switch (spec.target()) {
            case QUARKUS -> quarkusPom(spec);
            case MICRONAUT -> micronautPom(spec, j);
            default -> {
                var kafka = spec.target() == WorkerTarget.JAVA_KAFKA;
                var extra = kafka ? """
                                <dependency>
                                    <groupId>org.apache.kafka</groupId>
                                    <artifactId>kafka-clients</artifactId>
                                    <version>%s</version>
                                </dependency>
                        """.formatted(KAFKA_VERSION) : "";
                yield """
                        <?xml version="1.0" encoding="UTF-8"?>
                        <project xmlns="http://maven.apache.org/POM/4.0.0"
                                 xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                                 xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 http://maven.apache.org/xsd/maven-4.0.0.xsd">
                            <modelVersion>4.0.0</modelVersion>

                            <groupId>%1$s</groupId>
                            <artifactId>%2$s</artifactId>
                            <version>0.1.0-SNAPSHOT</version>
                            <name>%2$s</name>
                            <description>Serves task %3$s — %4$s. No framework.</description>

                            <properties>
                                <maven.compiler.release>21</maven.compiler.release>
                                <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
                                <exec.mainClass>%5$s.%6$sWorkerMain</exec.mainClass>
                            </properties>

                            <dependencies>
                                <dependency>
                                    <groupId>com.fasterxml.jackson.core</groupId>
                                    <artifactId>jackson-databind</artifactId>
                                    <version>%7$s</version>
                                </dependency>
                                <dependency>
                                    <groupId>com.fasterxml.jackson.datatype</groupId>
                                    <artifactId>jackson-datatype-jsr310</artifactId>
                                    <version>%7$s</version>
                                </dependency>
                        %8$s        <dependency>
                                    <groupId>org.junit.jupiter</groupId>
                                    <artifactId>junit-jupiter</artifactId>
                                    <version>%9$s</version>
                                    <scope>test</scope>
                                </dependency>
                                <dependency>
                                    <groupId>org.assertj</groupId>
                                    <artifactId>assertj-core</artifactId>
                                    <version>3.27.6</version>
                                    <scope>test</scope>
                                </dependency>
                            </dependencies>

                            <build>
                                <plugins>
                                    <plugin>
                                        <groupId>org.apache.maven.plugins</groupId>
                                        <artifactId>maven-surefire-plugin</artifactId>
                                        <version>%10$s</version>
                                    </plugin>
                                    <plugin>
                                        <!-- mvn compile exec:java runs the worker. -->
                                        <groupId>org.codehaus.mojo</groupId>
                                        <artifactId>exec-maven-plugin</artifactId>
                                        <version>%11$s</version>
                                    </plugin>
                                </plugins>
                            </build>
                        </project>
                        """.formatted(spec.groupIdOrDefault(), spec.artifactIdOrDefault(), j.ref,
                        kafka ? "plain Java on the engine's Kafka protocol" : "plain Java over the engine's HTTP worker API",
                        j.genPkg, j.pascal, JACKSON_VERSION, extra, JUNIT_VERSION, SUREFIRE_VERSION, EXEC_PLUGIN_VERSION);
            }
        };
    }

    private static String quarkusPom(WorkerSpec spec) {
        var j = new JavaNames(spec);
        return """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0"
                         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 http://maven.apache.org/xsd/maven-4.0.0.xsd">
                    <modelVersion>4.0.0</modelVersion>

                    <groupId>%1$s</groupId>
                    <artifactId>%2$s</artifactId>
                    <version>0.1.0-SNAPSHOT</version>
                    <name>%2$s</name>
                    <description>Serves task %3$s — Quarkus, over the engine's HTTP worker API.</description>

                    <properties>
                        <maven.compiler.release>21</maven.compiler.release>
                        <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
                        <quarkus.platform.version>%4$s</quarkus.platform.version>
                    </properties>

                    <dependencyManagement>
                        <dependencies>
                            <dependency>
                                <groupId>io.quarkus.platform</groupId>
                                <artifactId>quarkus-bom</artifactId>
                                <version>${quarkus.platform.version}</version>
                                <type>pom</type>
                                <scope>import</scope>
                            </dependency>
                        </dependencies>
                    </dependencyManagement>

                    <dependencies>
                        <dependency>
                            <groupId>io.quarkus</groupId>
                            <artifactId>quarkus-arc</artifactId>
                        </dependency>
                        <dependency>
                            <groupId>com.fasterxml.jackson.core</groupId>
                            <artifactId>jackson-databind</artifactId>
                        </dependency>
                        <dependency>
                            <groupId>com.fasterxml.jackson.datatype</groupId>
                            <artifactId>jackson-datatype-jsr310</artifactId>
                        </dependency>
                        <dependency>
                            <groupId>io.quarkus</groupId>
                            <artifactId>quarkus-junit5</artifactId>
                            <scope>test</scope>
                        </dependency>
                        <dependency>
                            <groupId>org.assertj</groupId>
                            <artifactId>assertj-core</artifactId>
                            <version>3.27.6</version>
                            <scope>test</scope>
                        </dependency>
                    </dependencies>

                    <build>
                        <plugins>
                            <plugin>
                                <!-- mvn quarkus:dev runs the worker; mvn package builds target/quarkus-app. -->
                                <groupId>io.quarkus.platform</groupId>
                                <artifactId>quarkus-maven-plugin</artifactId>
                                <version>${quarkus.platform.version}</version>
                                <extensions>true</extensions>
                                <executions>
                                    <execution>
                                        <goals>
                                            <goal>build</goal>
                                            <goal>generate-code</goal>
                                            <goal>generate-code-tests</goal>
                                        </goals>
                                    </execution>
                                </executions>
                            </plugin>
                            <plugin>
                                <groupId>org.apache.maven.plugins</groupId>
                                <artifactId>maven-surefire-plugin</artifactId>
                                <version>%5$s</version>
                                <configuration>
                                    <systemPropertyVariables>
                                        <java.util.logging.manager>org.jboss.logmanager.LogManager</java.util.logging.manager>
                                    </systemPropertyVariables>
                                </configuration>
                            </plugin>
                        </plugins>
                    </build>
                </project>
                """.formatted(spec.groupIdOrDefault(), spec.artifactIdOrDefault(), j.ref, QUARKUS_VERSION, SUREFIRE_VERSION);
    }

    private static String micronautPom(WorkerSpec spec, JavaNames j) {
        return """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0"
                         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 http://maven.apache.org/xsd/maven-4.0.0.xsd">
                    <modelVersion>4.0.0</modelVersion>

                    <parent>
                        <groupId>io.micronaut.platform</groupId>
                        <artifactId>micronaut-parent</artifactId>
                        <version>%4$s</version>
                        <relativePath/>
                    </parent>

                    <groupId>%1$s</groupId>
                    <artifactId>%2$s</artifactId>
                    <version>0.1.0-SNAPSHOT</version>
                    <packaging>${packaging}</packaging>
                    <name>%2$s</name>
                    <description>Serves task %3$s — Micronaut, over the engine's HTTP worker API.</description>

                    <properties>
                        <packaging>jar</packaging>
                        <jdk.version>21</jdk.version>
                        <release.version>21</release.version>
                        <micronaut.version>%4$s</micronaut.version>
                        <micronaut.runtime>none</micronaut.runtime>
                        <exec.mainClass>%5$s.Application</exec.mainClass>
                    </properties>

                    <dependencies>
                        <dependency>
                            <groupId>io.micronaut</groupId>
                            <artifactId>micronaut-inject</artifactId>
                        </dependency>
                        <dependency>
                            <groupId>io.micronaut</groupId>
                            <artifactId>micronaut-runtime</artifactId>
                        </dependency>
                        <dependency>
                            <groupId>com.fasterxml.jackson.core</groupId>
                            <artifactId>jackson-databind</artifactId>
                        </dependency>
                        <dependency>
                            <groupId>com.fasterxml.jackson.datatype</groupId>
                            <artifactId>jackson-datatype-jsr310</artifactId>
                        </dependency>
                        <dependency>
                            <groupId>ch.qos.logback</groupId>
                            <artifactId>logback-classic</artifactId>
                            <scope>runtime</scope>
                        </dependency>
                        <dependency>
                            <groupId>io.micronaut.test</groupId>
                            <artifactId>micronaut-test-junit5</artifactId>
                            <scope>test</scope>
                        </dependency>
                        <dependency>
                            <groupId>org.junit.jupiter</groupId>
                            <artifactId>junit-jupiter-engine</artifactId>
                            <scope>test</scope>
                        </dependency>
                        <dependency>
                            <groupId>org.assertj</groupId>
                            <artifactId>assertj-core</artifactId>
                            <scope>test</scope>
                        </dependency>
                    </dependencies>

                    <build>
                        <plugins>
                            <plugin>
                                <!-- mvn mn:run runs the worker. -->
                                <groupId>io.micronaut.maven</groupId>
                                <artifactId>micronaut-maven-plugin</artifactId>
                            </plugin>
                            <plugin>
                                <groupId>org.apache.maven.plugins</groupId>
                                <artifactId>maven-compiler-plugin</artifactId>
                                <configuration>
                                    <annotationProcessorPaths combine.children="append">
                                        <path>
                                            <groupId>io.micronaut</groupId>
                                            <artifactId>micronaut-inject-java</artifactId>
                                            <version>${micronaut.core.version}</version>
                                        </path>
                                    </annotationProcessorPaths>
                                    <compilerArgs>
                                        <arg>-Amicronaut.processing.group=%1$s</arg>
                                        <arg>-Amicronaut.processing.module=%2$s</arg>
                                    </compilerArgs>
                                </configuration>
                            </plugin>
                        </plugins>
                    </build>
                </project>
                """.formatted(spec.groupIdOrDefault(), spec.artifactIdOrDefault(), j.ref, MICRONAUT_VERSION, j.genPkg);
    }

    private static String plainReadme(WorkerSpec spec, JavaNames j) {
        var run = switch (spec.target()) {
            case JAVA_HTTP -> "mvn -q compile exec:java";
            case QUARKUS -> "mvn quarkus:dev";
            case MICRONAUT -> "mvn mn:run";
            default -> "mvn -q compile exec:java";
        };
        var out = new StringBuilder();
        out.append("# ").append(spec.artifactIdOrDefault()).append("\n\n");
        out.append(intro(spec)).append("\n\n");
        out.append(contractSummary(spec));
        out.append("## Your code\n\n")
                .append("`src/main/java/").append(j.pkg.replace('.', '/')).append('/').append(j.handler).append(".java` — ")
                .append("implement `handle`. Everything under `").append(j.genPkg.replace('.', '/')).append("` is generated from ")
                .append("`src/main/resources/tasks/").append(spec.contractFileName()).append("`: regenerate it when the contract changes, never edit it.\n\n")
                .append("Delivery is at-least-once: make the handler idempotent (a retried or redelivered task must not book twice).\n\n");
        out.append("## Test\n\n```sh\nmvn test\n```\n\n");
        if (spec.target() == WorkerTarget.JAVA_KAFKA) {
            out.append("The test drives the worker with kafka-clients' `MockConsumer` and `MockProducer`: no broker needed.\n\n");
            out.append("## Run\n\n")
                    .append("Against an engine in Kafka mode, with the step's topic (`").append(spec.topic()).append("`) on that broker:\n\n")
                    .append("```sh\nKAFKA_BROKERS=localhost:9092 ").append(run).append("\n```\n\n")
                    .append("| Variable | Default |\n|---|---|\n")
                    .append("| `KAFKA_BROKERS` | `localhost:9092` |\n")
                    .append("| `EC_TASK_TOPIC` | `").append(spec.topic()).append("` |\n")
                    .append("| `EC_REPLY_TOPIC` | `upstream` |\n")
                    .append("| `EC_GROUP_ID` | `").append(spec.artifactIdOrDefault()).append("` |\n\n")
                    .append("It consumes `task-execution-requested`, runs the ones for `").append(j.ref).append("` and replies ")
                    .append("`task-status-changed` keyed by process id, waiting for the broker's acknowledgement: a reply the broker ")
                    .append("refuses leaves the record uncommitted, so the task is delivered again instead of being lost. A redelivered ")
                    .append("task gets the reply it already got, without running the handler twice.\n");
        } else {
            out.append(runAgainstLocalEngine(spec, run));
        }
        return out.toString();
    }

    // ---------------------------------------------------------------------------------- embedded

    private List<GeneratedProjectFile> embedded(WorkerSpec spec) {
        var j = new JavaNames(spec);
        var files = new ArrayList<GeneratedProjectFile>();
        files.add(starter("pom.xml", embeddedPom(spec, j)));
        files.add(new GeneratedProjectFile("README.md", embeddedReadme(spec, j)));
        files.add(starter(".gitignore", "target/\n.idea/\n*.iml\n"));
        files.add(contractFile(spec, "src/main/resources/tasks/"));
        var sources = new TaskSourceGenerator(j.genPkg);
        for (var file : sources.typesFor(spec.contract(), j.genPkg)) {
            files.add(new GeneratedProjectFile(javaPath(file.packageName(), file.typeName()),
                    file.source().replace(TaskSourceGenerator.HEADER_TEXT, HEADER.strip())));
        }
        var provider = j.pascal + "TaskProvider";
        files.add(new GeneratedProjectFile(javaPath(j.genPkg, provider), HEADER + """
                package %1$s;

                import io.mateu.workflow.worker.api.TaskRegistration;
                import io.mateu.workflow.worker.api.TaskRegistrationProvider;
                import java.util.List;

                /**
                 * Registers task %2$s with {@link %3$s.%4$s}, without Spring: listed in
                 * META-INF/services/io.mateu.workflow.worker.api.TaskRegistrationProvider, so the engine's task registry
                 * finds it on the classpath. Generated — do not edit.
                 */
                public final class %5$s implements TaskRegistrationProvider {

                    @Override
                    public List<TaskRegistration<?, ?>> registrations() {
                        return List.of(new TaskRegistration<>("%6$s", %7$d, "%8$s",
                                %9$s.class, %10$s.class, new %3$s.%4$s()));
                    }
                }
                """.formatted(j.genPkg, j.ref, j.pkg, j.handler, provider, TaskSourceGenerator.escape(spec.id()), spec.version(),
                TaskSourceGenerator.escape(spec.topic()), j.inputType(), j.outputType())));
        files.add(new GeneratedProjectFile("src/main/resources/META-INF/services/io.mateu.workflow.worker.api.TaskRegistrationProvider",
                j.genPkg + "." + provider + "\n"));
        var typeImports = "import " + j.genPkg + "." + j.task + ";\n"
                + (j.hasInput ? "import " + j.genPkg + "." + j.input + ";\n" : "")
                + (j.hasOutput ? "import " + j.genPkg + "." + j.output + ";\n" : "");
        files.add(starter(javaPath(j.pkg, j.handler), "package " + j.pkg + ";\n\n"
                + sortImports(typeImports + "import io.mateu.workflow.worker.api.TaskContext;\n") + "\n"
                + "/** Serves task " + j.ref + ". Plain Java: no annotations; the generated provider registers it. */\n"
                + "public class " + j.handler + " implements " + j.task + " {\n\n"
                + "    @Override\n"
                + "    public " + j.outputType() + " handle(" + j.inputType() + " input, TaskContext context) {\n"
                + j.starterBody("        ") + "\n"
                + "    }\n"
                + "}\n"));
        files.add(starter(testPath(j.pkg, j.handler + "Test"), """
                package %1$s;

                import static org.assertj.core.api.Assertions.assertThat;

                import io.mateu.workflow.worker.api.TaskRegistrationProvider;
                import io.mateu.workflow.worker.api.TaskRegistry;
                import org.junit.jupiter.api.Test;

                /** The registration the engine finds through ServiceLoader, and the handler behind it. */
                class %2$sTest {

                    @Test
                    @SuppressWarnings({"unchecked", "rawtypes"})
                    void the_task_is_registered_without_spring_and_served() throws Exception {
                        var registry = new TaskRegistry(TaskRegistrationProvider.loadAll(getClass().getClassLoader()));
                        var registration = registry.lookup("%3$s");

                        assertThat(registration).isNotNull();
                        assertThat(registration.topic()).isEqualTo("%4$s");
                        var output = ((io.mateu.workflow.worker.api.TaskHandler) registration.handler()).handle(%5$s, null);
                        assertThat(output)%6$s;
                    }
                }
                """.formatted(j.pkg, j.handler, j.ref, TaskSourceGenerator.escape(spec.topic()), j.sampleInputRecord(), j.recordAssertion())));
        return files;
    }

    private static String embeddedPom(WorkerSpec spec, JavaNames j) {
        return """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0"
                         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 http://maven.apache.org/xsd/maven-4.0.0.xsd">
                    <modelVersion>4.0.0</modelVersion>

                    <groupId>%1$s</groupId>
                    <artifactId>%2$s</artifactId>
                    <version>0.1.0-SNAPSHOT</version>
                    <name>%2$s</name>
                    <description>Serves task %3$s inside an application that embeds the engine — plain Java, no Spring.</description>

                    <properties>
                        <maven.compiler.release>21</maven.compiler.release>
                        <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
                        <ec.version>%4$s</ec.version>
                    </properties>

                    <dependencies>
                        <!-- TaskHandler, TaskRegistration, TaskRegistrationProvider: Spring is optional there. -->
                        <dependency>
                            <groupId>io.mateu.workflow</groupId>
                            <artifactId>worker-api</artifactId>
                            <version>${ec.version}</version>
                        </dependency>
                        <dependency>
                            <groupId>org.junit.jupiter</groupId>
                            <artifactId>junit-jupiter</artifactId>
                            <version>%5$s</version>
                            <scope>test</scope>
                        </dependency>
                        <dependency>
                            <groupId>org.assertj</groupId>
                            <artifactId>assertj-core</artifactId>
                            <version>3.27.6</version>
                            <scope>test</scope>
                        </dependency>
                    </dependencies>

                    <build>
                        <plugins>
                            <plugin>
                                <groupId>org.apache.maven.plugins</groupId>
                                <artifactId>maven-surefire-plugin</artifactId>
                                <version>%6$s</version>
                            </plugin>
                        </plugins>
                    </build>
                </project>
                """.formatted(spec.groupIdOrDefault(), spec.artifactIdOrDefault(), j.ref, spec.ecVersionOrDefault(),
                JUNIT_VERSION, SUREFIRE_VERSION);
    }

    private static String embeddedReadme(WorkerSpec spec, JavaNames j) {
        return "# " + spec.artifactIdOrDefault() + "\n\n" + intro(spec) + "\n\n" + contractSummary(spec)
                + "## Your code\n\n`src/main/java/" + j.pkg.replace('.', '/') + "/" + j.handler + ".java` — implement `handle`. "
                + "It is plain Java: no annotation, no bean. `" + j.genPkg + "." + j.pascal + "TaskProvider` registers it, listed in "
                + "`META-INF/services/io.mateu.workflow.worker.api.TaskRegistrationProvider`; the engine's task registry loads every "
                + "provider on the classpath next to the `TaskRegistration` beans it already collects.\n\n"
                + "## Use it\n\nAdd this jar to an application that embeds the engine (`worker-embedded`, `workflow.mode=embedded`). "
                + "Steps with `task: " + j.ref + "` run in that JVM, with no broker and no HTTP.\n\n"
                + "## Test\n\n```sh\nmvn test\n```\n\nThe test loads the registration through `ServiceLoader`, as the engine does, and calls the handler.\n";
    }

    // ---------------------------------------------------------------------------------- shared text

    static String intro(WorkerSpec spec) {
        var description = spec.contract().hasNonNull("description") ? " — " + spec.contract().get("description").asText() : "";
        return "A worker for task `" + spec.id() + "@" + spec.version() + "`" + description + ". Generated by EventConductor "
                + "(" + spec.target().label() + ") from `" + spec.contractFileName() + "`.";
    }

    static String contractSummary(WorkerSpec spec) {
        var out = new StringBuilder("## The task\n\n");
        out.append("- **Topic**: `").append(spec.topic()).append("`\n");
        out.append("- **Input**: ").append(attributeList(spec.contract().get("input"))).append('\n');
        out.append("- **Output**: ").append(attributeList(spec.contract().get("output"))).append('\n');
        var errors = errors(spec.contract());
        if (!errors.isEmpty()) {
            var codes = new ArrayList<String>();
            errors.forEach(e -> codes.add("`" + e.get("code").asText() + "`"
                    + (e.hasNonNull("description") ? " (" + e.get("description").asText() + ")" : "")));
            out.append("- **Errors**: ").append(String.join(", ", codes)).append('\n');
        }
        return out.append('\n').toString();
    }

    private static String attributeList(JsonNode attributes) {
        if (!TaskSourceGenerator.hasAttributes(attributes)) {
            return "none";
        }
        var parts = new ArrayList<String>();
        attributes.fields().forEachRemaining(e -> parts.add("`" + e.getKey() + "` " + e.getValue().path("type").asText()
                + (e.getValue().path("required").asBoolean(false) ? " (required)" : "")));
        return String.join(", ", parts);
    }

    /** How to try an HTTP worker against the local engine (the IDE's, or the dev engine jar). */
    static String runAgainstLocalEngine(WorkerSpec spec, String command) {
        var workflow = spec.workflowSource() != null
                ? "3. Deploy `workflows/" + spec.workflowFile() + "` (from the IDE: *Deploy to engine*; or the console) and start it.\n"
                : "3. Deploy a workflow with an `ACTION` step `task: " + spec.id() + "@" + spec.version() + "` and start it.\n";
        return "## Run against the local engine\n\n"
                + "The engine hands tasks to HTTP workers only for the topics it is told to:\n\n"
                + "1. Start a local engine with the HTTP worker API on for `" + spec.topic() + "` — from the IDE (*Start local engine*), "
                + "with this in the project's `eventconductor-dev.properties`:\n\n"
                + "   ```properties\n   workflow.workers.http.enabled=true\n   workflow.workers.http.topics=" + spec.topic() + "\n   ```\n\n"
                + "   or by hand: `java -jar eventconductor-dev-engine.jar --spring.profiles.active=local "
                + "--workflow.workers.http.enabled=true --workflow.workers.http.topics=" + spec.topic() + "`.\n"
                + "2. Run the worker: `" + command + "` (`EC_URL` defaults to `http://localhost:8080`; set `EC_API_KEY` if the engine wants one).\n"
                + workflow
                + "\nThe process completes with the handler's output mapped onto it.\n";
    }

    static List<JsonNode> errors(JsonNode contract) {
        var list = new ArrayList<JsonNode>();
        var errors = contract.get("errors");
        if (errors != null && errors.isArray()) {
            errors.forEach(list::add);
        }
        return list;
    }

    static String workflowId(WorkerSpec spec) {
        if (spec.workflowSource() == null) {
            return spec.id();
        }
        for (var line : spec.workflowSource().split("\n")) {
            if (line.startsWith("id:")) {
                return line.substring(3).trim().replace("\"", "").replace("'", "");
            }
        }
        return spec.id();
    }

    private static GeneratedProjectFile contractFile(WorkerSpec spec, String dir) {
        var text = spec.contractSource() != null ? spec.contractSource() : ContractYaml.write(spec.contract());
        return new GeneratedProjectFile(dir + spec.contractFileName(), text);
    }

    static final String HEADER = "// Generated by EventConductor from a task contract. Do not edit: regenerate instead.\n";

    static GeneratedProjectFile starter(String path, String content) {
        return new GeneratedProjectFile(path, content, true);
    }

    private static GeneratedProjectFile java(GeneratedJavaFile file) {
        return new GeneratedProjectFile(javaPath(file.packageName(), file.typeName()),
                file.source().replace(TaskSourceGenerator.HEADER_TEXT, HEADER.strip()));
    }

    private static String javaPath(String pkg, String type) {
        return "src/main/java/" + pkg.replace('.', '/') + "/" + type + ".java";
    }

    private static String testPath(String pkg, String type) {
        return "src/test/java/" + pkg.replace('.', '/') + "/" + type + ".java";
    }

    private static String sortImports(String imports) {
        var lines = new ArrayList<>(List.of(imports.split("\n")));
        lines.removeIf(String::isBlank);
        lines.sort(String::compareTo);
        return String.join("\n", lines) + "\n";
    }

    static String template(String name, String pkg) {
        var path = "templates/workers/" + name;
        try (var in = WorkerGenerator.class.getClassLoader().getResourceAsStream(path)) {
            if (in == null) {
                throw new IllegalStateException("Missing template resource: " + path);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).replace("__PACKAGE__", pkg);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
