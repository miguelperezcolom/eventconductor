package io.mateu.workflow.runner;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What a run is asked to do, from its command line:
 *
 * <pre>
 * java -jar workflow-runner-exec.jar workflows/booking.ec.yaml [options]
 * </pre>
 *
 * @param file          the definition to run; its directory is imported too, so the PROCESS steps it calls resolve
 * @param workflow      the id of the definition to run, when it is not the file's (or there is no file: then the
 *                      definitions come from {@code definitions} or the classpath's {@code workflows/})
 * @param definitions   more files or directories to import
 * @param variables     the start variables, as JSON text (an object)
 * @param businessKey   the process's business key; generated when null
 * @param scenario      a test-kit scenario file — its answers, start variables and {@code then} actions — and, after
 *                      {@code #}, the name of the scenario in it (the first one when absent)
 * @param offline       nothing leaves the process: HTTP_CALL, LLM_CALL and AGENT steps fail unless stubbed, as in a test
 * @param interactive   whether to ask on the console for what nothing answers (USER_TASKs …); without it the run
 *                      stops there with exit code {@value WorkflowRunner#EXIT_NEEDS_INPUT}
 * @param timeout       the most wall-clock time the run may take; null for no limit
 * @param saveScenario  where to write the run as a scenario file (answers given, time moved, how it ended)
 * @param verbose       every step transition and engine log line, not only how each step ended
 * @param properties    Spring properties for the engine and its workers ({@code -Dkey=value} or {@code --set key=value})
 * @param configs       Spring configuration files to read as well — the project's {@code eventconductor-dev.properties}
 *                      with its {@code workflow.http.connections.*}, as the IDE's local engine reads it; a missing one
 *                      is skipped
 * @param debugPort     the port to listen on for a debugger (DAP, see {@code DEBUG-PROTOCOL.md}); 0 for a free one;
 *                      null for no debugger
 * @param debugWait     whether the run waits for the debugger's {@code configurationDone} before it starts
 */
public record RunOptions(Path file, String workflow, List<Path> definitions, String variables, String businessKey,
                         String scenario, boolean offline, boolean interactive, Duration timeout, Path saveScenario,
                         boolean verbose, Map<String, String> properties, List<Path> configs, Integer debugPort,
                         boolean debugWait) {

    static final String USAGE = """
            Usage: workflow-runner [<definition file>] [options]

            Runs one workflow in this process and exits when the process ends:
            0 completed · 1 ended otherwise (error, compensated, cancelled) or a scenario expectation failed ·
            2 bad arguments or definitions · 3 waiting for input with --no-input, or for something no one will send ·
            4 timed out.

              --workflow <id>            the definition to run (default: the file's)
              --definitions <path>       more definition files or directories to import (repeatable)
              --variables <json>         start variables, a JSON object
              --variables-file <path>    start variables from a JSON or YAML file
              --business-key <key>       the process's business key (default: generated)
              --scenario <file>[#name]   answers, variables and actions from a test-kit scenario
              --offline                  stub-or-fail HTTP_CALL / LLM_CALL / AGENT, as in a test
              --no-input                 never ask on the console; stop with exit code 3 instead
              --timeout <ISO-8601>       wall-clock limit, e.g. PT2M
              --save-scenario <file>     write this run as a scenario file
              --verbose                  every transition and engine log line
              --set <key=value>          a Spring property (repeatable); -Dkey=value works too
              --config <file>            a Spring properties or YAML file, e.g. the project's
                                         eventconductor-dev.properties (repeatable; a missing one is skipped)
              --debug <port>             listen for a debugger (DAP) on 127.0.0.1:<port>, 0 for a free one;
                                         the run starts once it is configured
              --debug-no-wait            with --debug: start at once, a debugger may attach later
              --help
            """;

    /** Thrown for arguments that do not make a run; its message says what is wrong. */
    static final class InvalidArguments extends RuntimeException {
        InvalidArguments(String message) {
            super(message);
        }
    }

    /** Thrown for {@code --help}. */
    static final class HelpRequested extends RuntimeException {
        HelpRequested() {
            super(USAGE);
        }
    }

    static RunOptions parse(String... args) {
        Path file = null;
        String workflow = null;
        var definitions = new ArrayList<Path>();
        String variables = null;
        String businessKey = null;
        String scenario = null;
        var offline = false;
        var interactive = true;
        Duration timeout = null;
        Path saveScenario = null;
        var verbose = false;
        var properties = new LinkedHashMap<String, String>();
        var configs = new ArrayList<Path>();
        Integer debugPort = null;
        var debugWait = true;
        for (var i = 0; i < args.length; i++) {
            var arg = args[i];
            switch (arg) {
                case "--help", "-h" -> throw new HelpRequested();
                case "--workflow" -> workflow = value(args, ++i, arg);
                case "--definitions" -> definitions.add(Path.of(value(args, ++i, arg)));
                case "--variables" -> variables = value(args, ++i, arg);
                case "--variables-file" -> variables = Json.readObject(Path.of(value(args, ++i, arg)));
                case "--business-key" -> businessKey = value(args, ++i, arg);
                case "--scenario" -> scenario = value(args, ++i, arg);
                case "--offline" -> offline = true;
                case "--no-input" -> interactive = false;
                case "--timeout" -> {
                    var text = value(args, ++i, arg);
                    try {
                        timeout = Duration.parse(text);
                    } catch (RuntimeException e) {
                        throw new InvalidArguments("--timeout takes an ISO-8601 duration such as PT2M, not '" + text + "'");
                    }
                }
                case "--save-scenario" -> saveScenario = Path.of(value(args, ++i, arg));
                case "--verbose", "-v" -> verbose = true;
                case "--set" -> property(properties, value(args, ++i, arg));
                case "--config" -> configs.add(Path.of(value(args, ++i, arg)));
                case "--debug" -> {
                    var text = value(args, ++i, arg);
                    try {
                        debugPort = Integer.valueOf(text);
                    } catch (NumberFormatException e) {
                        throw new InvalidArguments("--debug takes a port number (0 for a free one), not '" + text + "'");
                    }
                    if (debugPort < 0 || debugPort > 65535) {
                        throw new InvalidArguments("--debug takes a port number between 0 and 65535");
                    }
                }
                case "--debug-no-wait" -> debugWait = false;
                default -> {
                    if (arg.startsWith("-D") && arg.length() > 2) {
                        property(properties, arg.substring(2));
                    } else if (arg.startsWith("-")) {
                        throw new InvalidArguments("Unknown option " + arg);
                    } else if (file == null) {
                        file = Path.of(arg);
                    } else {
                        throw new InvalidArguments("One definition file per run (got " + file + " and " + arg + ")");
                    }
                }
            }
        }
        if (file == null && workflow == null && scenario == null) {
            throw new InvalidArguments("Name the definition to run: a file, --workflow <id> or --scenario <file>");
        }
        return new RunOptions(file, workflow, List.copyOf(definitions), variables, businessKey, scenario, offline,
                interactive, timeout, saveScenario, verbose, Map.copyOf(properties), List.copyOf(configs), debugPort, debugWait);
    }

    private static String value(String[] args, int index, String option) {
        if (index >= args.length || args[index].startsWith("--")) {
            throw new InvalidArguments(option + " needs a value");
        }
        return args[index];
    }

    private static void property(Map<String, String> properties, String assignment) {
        var equals = assignment.indexOf('=');
        if (equals <= 0) {
            throw new InvalidArguments("A property is key=value, not '" + assignment + "'");
        }
        properties.put(assignment.substring(0, equals), assignment.substring(equals + 1));
    }

    /** The scenario file, without the {@code #name} part. */
    String scenarioFile() {
        if (scenario == null) {
            return null;
        }
        var hash = scenario.lastIndexOf('#');
        return hash > 0 ? scenario.substring(0, hash) : scenario;
    }

    /** The scenario's name after {@code #}, or null for the file's first. */
    String scenarioName() {
        if (scenario == null) {
            return null;
        }
        var hash = scenario.lastIndexOf('#');
        return hash > 0 ? scenario.substring(hash + 1) : null;
    }
}
