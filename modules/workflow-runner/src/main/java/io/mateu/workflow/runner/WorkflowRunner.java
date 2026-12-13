package io.mateu.workflow.runner;

import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.imports.DerivedIds;
import io.mateu.workflow.test.Scenario;
import io.mateu.workflow.test.WorkflowTestRuntime;
import org.springframework.boot.Banner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Runs one workflow in this process and exits when its process ends — what an IDE's Run does with a workflow, as
 * it does with a class that has a {@code main}:
 *
 * <pre>
 * java -jar workflow-runner-&lt;version&gt;-exec.jar workflows/booking.ec.yaml --variables '{"guest":"Ann"}'
 * </pre>
 *
 * The engine runs in memory (the test kit's runtime). Steps call out for real — HTTP_CALL, LLM_CALL — unless a
 * {@code --scenario} stubs them or {@code --offline} forbids it; what nothing answers (a USER_TASK, a task whose
 * worker is not here, a message) is asked on the console; timers, timeouts and retry backoffs happen at once, the
 * engine's clock jumping to them. See {@link RunOptions#USAGE} for the options and the exit codes.
 */
public final class WorkflowRunner {

    static final int EXIT_COMPLETED = 0;
    static final int EXIT_ENDED = 1;
    static final int EXIT_INVALID = 2;
    static final int EXIT_NEEDS_INPUT = 3;
    static final int EXIT_TIMED_OUT = 4;
    static final int EXIT_ABORTED = 130;

    /** Spring properties every run boots with — the test kit's, plus no cron and a quiet log. */
    static final Map<String, String> ENGINE_PROPERTIES = Map.ofEntries(
            Map.entry("workflow.mode", "embedded"),
            Map.entry("workflow.persistence", "memory"),
            // The run drives every scheduler itself and moves the clock to what is due: nothing ticks on real time.
            Map.entry("workflow.schedulers.background", "false"),
            // Tasks run on the calling thread, so a call returns once the engine is done.
            Map.entry("workflow.embedded.worker-threads", "0"),
            Map.entry("forms.embedded.serve-user-tasks", "false"),
            // One process, the one started: no cron starts besides it.
            Map.entry("workflow.cron-enabled", "false"),
            Map.entry("spring.main.web-application-type", "none"),
            Map.entry("spring.main.banner-mode", "off"),
            Map.entry("spring.main.log-startup-info", "false"),
            // The run's own output is the console; the engine and its frameworks speak only when something is wrong.
            Map.entry("logging.level.root", "ERROR"),
            Map.entry("logging.level.io.mateu", "ERROR"));

    private final InputStream in;
    private final PrintStream out;
    private final PrintStream err;

    WorkflowRunner(InputStream in, PrintStream out, PrintStream err) {
        this.in = in;
        this.out = out;
        this.err = err;
    }

    public static void main(String[] args) {
        var out = new PrintStream(new java.io.FileOutputStream(java.io.FileDescriptor.out), true, StandardCharsets.UTF_8);
        var err = new PrintStream(new java.io.FileOutputStream(java.io.FileDescriptor.err), true, StandardCharsets.UTF_8);
        System.exit(new WorkflowRunner(System.in, out, err).run(args));
    }

    int run(String... args) {
        RunOptions options;
        try {
            options = RunOptions.parse(args);
        } catch (RunOptions.HelpRequested help) {
            out.print(RunOptions.USAGE);
            return EXIT_COMPLETED;
        } catch (RunOptions.InvalidArguments e) {
            err.println(e.getMessage());
            err.print(RunOptions.USAGE);
            return EXIT_INVALID;
        }
        try {
            return run(options);
        } catch (RunOptions.InvalidArguments e) {
            err.println(e.getMessage());
            return EXIT_INVALID;
        }
    }

    int run(RunOptions options) {
        if (options.debugPort() == null) {
            return run(options, out, null);
        }
        if (options.file() != null && !Files.isRegularFile(options.file())) {
            throw new RunOptions.InvalidArguments("No definition file at " + options.file().toAbsolutePath());
        }
        java.net.ServerSocket server;
        try {
            server = new java.net.ServerSocket(options.debugPort(), 1, java.net.InetAddress.getLoopbackAddress());
        } catch (IOException e) {
            throw new RunOptions.InvalidArguments("Cannot listen for a debugger on port " + options.debugPort() + ": "
                    + e.getMessage());
        }
        // First, before the engine boots: the IDE waits for this line to connect.
        out.println(LISTENING + server.getLocalPort());
        out.flush();
        debugInput = new LineSource.Merged(in);
        var session = DebugSession.listen(server, debugInput, definitionFiles(options));
        var mirrored = new PrintStream(new MirroredOutput(out, text -> session.output(text, "stdout")), true,
                StandardCharsets.UTF_8);
        var exit = EXIT_ABORTED;
        try {
            exit = run(options, mirrored, session);
            return exit;
        } finally {
            mirrored.flush();
            session.finish(exit);
        }
    }

    /** The line a debug run prints first, followed by the port: what an IDE waits for to connect. */
    static final String LISTENING = "EventConductor debugger listening on 127.0.0.1:";

    /** Where a debug run's console answers come from: stdin and the debugger's REPL. */
    private LineSource.Merged debugInput;

    /** The definition files of a run, by path, with the id each holds: where breakpoints and frames point. */
    private Map<Path, String> definitionFiles(RunOptions options) {
        var files = new LinkedHashMap<Path, String>();
        var file = options.file();
        if (file != null) {
            for (var sibling : siblings(file)) {
                putId(files, sibling, sibling.toAbsolutePath().getParent());
            }
            putId(files, file, file.toAbsolutePath().getParent());
        }
        for (var location : options.definitions()) {
            if (Files.isDirectory(location)) {
                try (Stream<Path> walk = Files.walk(location)) {
                    walk.filter(Files::isRegularFile).filter(WorkflowRunner::looksLikeADefinition)
                            .forEach(path -> putId(files, path, location.toAbsolutePath()));
                } catch (IOException ignored) {
                    // what cannot be listed has no breakpoints
                }
            } else if (Files.isRegularFile(location)) {
                putId(files, location, location.toAbsolutePath().getParent());
            }
        }
        return files;
    }

    private static void putId(Map<Path, String> files, Path file, Path root) {
        try {
            var declared = declaredId(file);
            var absolute = file.toAbsolutePath();
            files.put(absolute, declared != null ? declared : DerivedIds.forFile(root, absolute));
        } catch (RuntimeException unreadable) {
            // not a definition this run can point at
        }
    }

    private static boolean looksLikeADefinition(Path path) {
        var name = path.getFileName().toString();
        return name.endsWith(".ec.yaml") || name.endsWith(".ec.yml") || name.endsWith(".ec") || name.endsWith(".json")
                || name.endsWith(".workflow.yaml") || name.endsWith(".workflow.yml");
    }

    private int run(RunOptions options, PrintStream out, DebugSession session) {
        var file = options.file();
        if (file != null && !Files.isRegularFile(file)) {
            throw new RunOptions.InvalidArguments("No definition file at " + file.toAbsolutePath());
        }
        var scenario = options.scenario() == null ? null : scenario(options);
        var variables = Json.object(options.variables(), "--variables");

        var application = new SpringApplication(RunnerApplication.class);
        application.setWebApplicationType(WebApplicationType.NONE);
        application.setBannerMode(Banner.Mode.OFF);
        application.setLogStartupInfo(false);
        var properties = new LinkedHashMap<String, Object>(ENGINE_PROPERTIES);
        if (options.verbose()) {
            properties.put("logging.level.io.mateu.workflow", "WARN");
        }
        properties.putAll(options.properties());
        application.setDefaultProperties(properties);
        // The user's own properties win over the defaults above, the way -D wins over a properties file.
        var commandLine = new java.util.ArrayList<String>();
        options.properties().forEach((key, value) -> commandLine.add("--" + key + "=" + value));
        if (!options.configs().isEmpty()) {
            commandLine.add("--spring.config.additional-location=" + options.configs().stream()
                    .map(config -> "optional:file:" + config.toAbsolutePath())
                    .collect(java.util.stream.Collectors.joining(",")));
        }

        long started = System.nanoTime();
        try (var context = application.run(commandLine.toArray(String[]::new))) {
            var runtime = context.getBean(WorkflowTestRuntime.class);
            var observer = context.getBean(RunObserver.class);
            var steps = new Steps(context.getBean(WorkflowDefinitionRepository.class),
                    context.getBean(io.mateu.workflow.application.out.ProcessRepository.class));
            runtime.begin();
            runtime.liveCalls(!options.offline());

            String workflow;
            try {
                workflow = deploy(runtime, options, scenario);
            } catch (AssertionError e) {
                err.println(e.getMessage());
                return EXIT_INVALID;
            }

            observer.listen(new ConsoleReporter(out, steps, options.verbose()));
            Prompter prompter;
            if (!options.interactive()) {
                prompter = Prompter.NO_ONE;
            } else if (session != null) {
                prompter = new ConsolePrompter(debugInput, out);
            } else {
                prompter = new ConsolePrompter(new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8)), out);
            }
            if (session != null) {
                session.attach(runtime, context.getBean(io.mateu.workflow.application.out.ProcessRepository.class),
                        context.getBean(io.mateu.workflow.application.out.StepExecutionRepository.class), steps);
                observer.listen(session);
                if (options.debugWait() && !session.awaitConfiguration()) {
                    err.println("The debugger went away before the run started");
                    return EXIT_ABORTED;
                }
            }
            var recorder = new ScenarioRecorder(steps);
            var run = new LocalRun(runtime, steps, prompter, observer, recorder, options.timeout());
            if (session != null) {
                run.stopWhen(session::terminateRequested);
            }

            out.println("▶ " + (scenario != null ? "scenario '" + scenario.name() + "' — " : "") + "workflow '" + workflow
                    + "'" + (file == null ? "" : " from " + file) + (options.offline() ? " (offline)" : ""));
            LocalRun.Result result;
            try {
                result = scenario != null ? run.run(scenario) : run.run(workflow, options.businessKey(), variables);
            } catch (AssertionError | IllegalArgumentException e) {
                // A scenario's action that does not apply, an answer the step cannot take.
                err.println(e.getMessage());
                return EXIT_INVALID;
            }

            var exit = report(result, started);
            if (scenario != null && result.outcome() != LocalRun.Outcome.ABORTED
                    && result.outcome() != LocalRun.Outcome.TIMED_OUT) {
                try {
                    runtime.checkExpectations(scenario, result.process());
                    if (scenario.spec().has("expect")) {
                        out.println("  ✓ the scenario's expectations hold");
                    }
                } catch (AssertionError e) {
                    out.println("  ✗ the scenario's expectations do not hold:");
                    e.getMessage().lines().forEach(line -> out.println("    " + line));
                    exit = Math.max(exit, EXIT_ENDED);
                }
            }
            if (options.saveScenario() != null && LocalRun.ENDED.contains(result.process().status())) {
                recorder.write(options.saveScenario());
                out.println("  scenario written to " + options.saveScenario());
            }
            return exit;
        }
    }

    /** Imports the definitions; returns the id of the one to run. */
    private String deploy(WorkflowTestRuntime runtime, RunOptions options, Scenario scenario) {
        var file = options.file();
        if (file != null) {
            runtime.deploy(file);
            // Its neighbours, so the PROCESS steps it calls resolve; one that does not import is not this run's problem.
            for (var sibling : siblings(file)) {
                try {
                    runtime.deploy(sibling);
                } catch (AssertionError | RuntimeException e) {
                    if (options.verbose()) {
                        out.println("  (skipped " + sibling.getFileName() + ": " + Json.brief(e.getMessage(), 200) + ")");
                    }
                }
            }
            // The file itself last, so a neighbour declaring its id does not shadow it.
            runtime.deploy(file);
        }
        for (var location : options.definitions()) {
            runtime.deploy(location);
        }
        if (options.workflow() != null) {
            return options.workflow();
        }
        if (scenario != null) {
            return scenario.workflow();
        }
        return idOf(file);
    }

    /** The id of the definition in {@code file}: the one it declares, or the one its name derives. */
    static String idOf(Path file) {
        var declared = declaredId(file);
        if (declared != null) {
            return declared;
        }
        var absolute = file.toAbsolutePath();
        return DerivedIds.forFile(absolute.getParent(), absolute);
    }

    /** The id {@code file} declares, or null. */
    static String declaredId(Path file) {
        try {
            var text = Files.readString(file);
            var name = file.getFileName().toString().toLowerCase();
            var node = name.endsWith(".json") ? Json.JSON.readTree(text) : Json.YAML.readTree(text);
            if (node != null && node.hasNonNull("id") && !node.get("id").asText().isBlank()) {
                return node.get("id").asText();
            }
            return null;
        } catch (IOException e) {
            throw new RunOptions.InvalidArguments("Cannot read " + file + ": " + e.getMessage());
        }
    }

    private static List<Path> siblings(Path file) {
        var directory = file.toAbsolutePath().getParent();
        var self = file.toAbsolutePath().normalize();
        try (Stream<Path> listing = Files.list(directory)) {
            return listing.filter(Files::isRegularFile)
                    .filter(path -> !path.toAbsolutePath().normalize().equals(self))
                    .filter(path -> {
                        var name = path.getFileName().toString();
                        return name.endsWith(".ec.yaml") || name.endsWith(".ec.yml") || name.endsWith(".ec")
                                || name.endsWith(".workflow.yaml") || name.endsWith(".workflow.yml");
                    })
                    .sorted()
                    .toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    private Scenario scenario(RunOptions options) {
        List<Scenario> scenarios;
        try {
            scenarios = Scenario.load(options.scenarioFile());
        } catch (RuntimeException e) {
            throw new RunOptions.InvalidArguments("Cannot read the scenario " + options.scenarioFile() + ": " + e.getMessage());
        }
        if (scenarios.isEmpty()) {
            throw new RunOptions.InvalidArguments("No scenario in " + options.scenarioFile());
        }
        var name = options.scenarioName();
        if (name == null) {
            return scenarios.getFirst();
        }
        return scenarios.stream().filter(candidate -> name.equals(candidate.name())).findFirst()
                .orElseThrow(() -> new RunOptions.InvalidArguments("No scenario named '" + name + "' in "
                        + options.scenarioFile() + " (it has " + scenarios.stream().map(Scenario::name).toList() + ")"));
    }

    private int report(LocalRun.Result result, long started) {
        var process = result.process();
        var seconds = (System.nanoTime() - started) / 1e9;
        out.println();
        switch (result.outcome()) {
            case COMPLETED, ENDED -> out.printf(java.util.Locale.ROOT, "■ %s · business key %s · %.1f s%n",
                    process.status(), process.businessKey(), seconds);
            case NEEDS_INPUT -> out.printf("■ stopped, still %s: %s%n", process.status(), result.detail());
            case TIMED_OUT -> out.printf("■ timed out, still %s: %s%n", process.status(), result.detail());
            case ABORTED -> out.printf("■ aborted: %s%n", result.detail());
        }
        var variables = process.variables();
        if (!variables.isEmpty()) {
            out.println("  variables:");
            variables.forEach((name, value) -> out.println("    " + name + " = " + Json.brief(value, 200)));
        }
        return switch (result.outcome()) {
            case COMPLETED -> EXIT_COMPLETED;
            case ENDED -> EXIT_ENDED;
            case NEEDS_INPUT -> EXIT_NEEDS_INPUT;
            case TIMED_OUT -> EXIT_TIMED_OUT;
            case ABORTED -> EXIT_ABORTED;
        };
    }
}
