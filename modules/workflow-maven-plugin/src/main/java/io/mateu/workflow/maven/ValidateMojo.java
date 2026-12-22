package io.mateu.workflow.maven;

import io.mateu.workflow.analysis.FormDrawing;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * Validates EventConductor workflow, form and rule definitions (JSON or YAML) against their
 * published specifications, failing the build on any violation.
 *
 * <p>By default it scans, under the project's resources, {@code workflows/}, {@code forms/}
 * and {@code rules/} for {@code *.ec}, {@code *.form.yaml}, {@code *.ecform}, {@code *.ecrule}, {@code *.json},
 * {@code *.yaml} and {@code *.yml} files — the same six the engine imports. Workflows, rules and task
 * contracts are also what the engines load from the classpath; forms are not — the forms engine reads them
 * through {@code forms.directory-import} or {@code forms.git-import} — so {@code forms/} is simply where a
 * project keeps the forms it ships that way, and {@code formsDirectory} can point anywhere else. Each
 * directory is validated against the matching specification.
 *
 * <p>A {@code cron.yaml} (or {@code cron.yml}) under the workflows directory is a schedule file, and an
 * {@code events.yaml} (or {@code events.yml}) an event-trigger file, not a definition: each is validated
 * against its own schema, with the engine's rules (cron and zone; destination, type and id), and
 * every entry must name a workflow defined in that directory.
 */
@Mojo(name = "validate", defaultPhase = LifecyclePhase.PROCESS_RESOURCES, threadSafe = true)
public class ValidateMojo extends AbstractMojo {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final YAMLMapper YAML = new YAMLMapper();

    /** Directory holding workflow definitions. */
    @Parameter(defaultValue = "${project.basedir}/src/main/resources/workflows")
    File workflowsDirectory;

    /**
     * Directory holding form definitions. Validated only: the forms engine never loads forms from the
     * classpath, it imports them with {@code forms.directory-import} or {@code forms.git-import}, so point
     * this wherever those read from (the default suits a repository that keeps them beside the workflows).
     */
    @Parameter(defaultValue = "${project.basedir}/src/main/resources/forms")
    File formsDirectory;

    /** Directory holding rule definitions. */
    @Parameter(defaultValue = "${project.basedir}/src/main/resources/rules")
    File rulesDirectory;

    /** Directory holding task contracts ({@code .ectask}). */
    @Parameter(defaultValue = "${project.basedir}/src/main/resources/tasks")
    File tasksDirectory;

    /**
     * Directory holding connectors ({@code .ecconnector}): validated, and what an HTTP_CALL step's
     * {@code operation} is checked against — together with the connectors on this plugin's own classpath
     * ({@code connectors/**}, e.g. a connector pack added to the plugin's {@code <dependencies>}).
     */
    @Parameter(defaultValue = "${project.basedir}/src/main/resources/connectors")
    File connectorsDirectory;

    /** Validate workflow definitions. */
    @Parameter(property = "eventconductor.validate.workflows", defaultValue = "true")
    boolean validateWorkflows;

    /** Validate form definitions. */
    @Parameter(property = "eventconductor.validate.forms", defaultValue = "true")
    boolean validateForms;

    /** Validate rule definitions. */
    @Parameter(property = "eventconductor.validate.rules", defaultValue = "true")
    boolean validateRules;

    /** Validate task contracts. */
    @Parameter(property = "eventconductor.validate.tasks", defaultValue = "true")
    boolean validateTasks;

    /** Fail the build when a definition is invalid (otherwise only warn). */
    @Parameter(property = "eventconductor.validate.failOnError", defaultValue = "true")
    boolean failOnError;

    /** Fail the build when a configured directory has no definitions at all. */
    @Parameter(property = "eventconductor.validate.failOnMissing", defaultValue = "false")
    boolean failOnMissing;

    /** Skip validation entirely. */
    @Parameter(property = "eventconductor.validate.skip", defaultValue = "false")
    boolean skip;

    @Override
    public void execute() throws MojoExecutionException, MojoFailureException {
        if (skip) {
            getLog().info("EventConductor definition validation skipped (eventconductor.validate.skip=true).");
            return;
        }

        SpecValidator validator = new SpecValidator();
        List<String> failures = new ArrayList<>();
        int validated = 0;

        validated += validateConnectors(validator, failures);
        if (validateWorkflows) {
            validated += validateDirectory(validator, SpecValidator.Kind.WORKFLOW, workflowsDirectory, failures);
            validated += validateCronFiles(validator, failures);
            validated += validateEventFiles(validator, failures);
        }
        if (validateForms) {
            int forms = validateDirectory(validator, SpecValidator.Kind.FORM, formsDirectory, failures);
            if (forms > 0) {
                getLog().info("EventConductor: " + forms + " form(s) validated in " + formsDirectory
                        + " — forms are not loaded from the classpath; ship them with forms.directory-import"
                        + " or forms.git-import.");
            }
            validated += forms;
        }
        if (validateRules) {
            validated += validateDirectory(validator, SpecValidator.Kind.RULE, rulesDirectory, failures);
        }
        if (validateTasks) {
            validated += validateDirectory(validator, SpecValidator.Kind.TASK, tasksDirectory, failures);
            crossCheckTasks(failures);
        }

        if (!failures.isEmpty()) {
            String report = "EventConductor definition validation found " + failures.size()
                    + " problem(s):\n\n" + String.join("\n", failures);
            if (failOnError) {
                throw new MojoFailureException(report);
            }
            getLog().warn(report);
            return;
        }

        getLog().info("EventConductor: " + validated + " definition(s) validated successfully.");
    }

    /** Validates the project's connectors and makes the valid ones nameable by the workflows validated next. */
    private int validateConnectors(SpecValidator validator, List<String> failures) throws MojoExecutionException {
        if (connectorsDirectory == null || !connectorsDirectory.isDirectory()) {
            return 0;
        }
        List<Path> files;
        try (Stream<Path> walk = Files.walk(connectorsDirectory.toPath())) {
            files = walk.filter(Files::isRegularFile)
                    .filter(file -> ClasspathConnectors.isConnectorFile(file.getFileName().toString())).sorted().toList();
        } catch (IOException e) {
            throw new MojoExecutionException("Could not scan " + connectorsDirectory, e);
        }
        for (Path file : files) {
            JsonNode document;
            try {
                document = YAML.readTree(file.toFile());
            } catch (IOException e) {
                failures.add(file + ": could not parse (" + e.getMessage() + ")");
                continue;
            }
            List<String> violations = validator.validate(SpecValidator.Kind.CONNECTOR, document);
            if (violations.isEmpty()) {
                validator.addConnector(document);
            } else {
                failures.add(file + ":\n  - " + String.join("\n  - ", violations));
            }
        }
        return files.size();
    }

    private int validateDirectory(SpecValidator validator, SpecValidator.Kind kind, File directory,
                                  List<String> failures) throws MojoExecutionException, MojoFailureException {
        if (directory == null || !directory.isDirectory()) {
            if (failOnMissing) {
                throw new MojoFailureException("No " + kind.name().toLowerCase()
                        + " directory found at " + directory);
            }
            getLog().debug("Skipping " + kind + " validation, no directory at " + directory);
            return 0;
        }

        // A file that says it is another kind (charge.task.yaml among the workflows…) is that kind's.
        List<Path> files = listDefinitionFiles(directory.toPath()).stream()
                .filter(file -> !declaresOtherKind(file, kind)).toList();
        if (files.isEmpty() && failOnMissing) {
            throw new MojoFailureException("No " + kind.name().toLowerCase()
                    + " definitions found under " + directory);
        }

        int count = 0;
        for (Path file : files) {
            count++;
            JsonNode document;
            try {
                document = parse(file);
            } catch (IOException e) {
                failures.add(file + ": could not parse (" + e.getMessage() + ")");
                continue;
            }
            List<String> violations = new java.util.ArrayList<>(validator.validate(kind, document));
            if (kind == SpecValidator.Kind.FORM) {
                violations.addAll(drawingViolations(file, document));
            }
            if (violations.isEmpty()) {
                getLog().debug("Valid " + kind + ": " + file);
            } else {
                failures.add(file + ":\n  - " + String.join("\n  - ", violations));
            }
            // Warnings never fail the build, regardless of failOnError.
            validator.warnings(kind, document)
                    .forEach(warning -> getLog().warn(file + ": " + warning));
        }
        return count;
    }

    private static List<Path> listDefinitionFiles(Path directory) throws MojoExecutionException {
        try (Stream<Path> walk = Files.walk(directory)) {
            return walk.filter(Files::isRegularFile)
                    .filter(ValidateMojo::isDefinitionFile)
                    .sorted()
                    .toList();
        } catch (IOException e) {
            throw new MojoExecutionException("Could not scan " + directory, e);
        }
    }

    /** What keeps the {@code .ui.yaml} next to a form from arranging it — what the engine's import refuses. */
    static List<String> drawingViolations(Path form, JsonNode document) {
        var fields = new java.util.ArrayList<String>();
        document.path("fields").forEach(field -> fields.add(field.path("id").asText()));
        for (var name : FormDrawing.namesFor(form.getFileName().toString())) {
            var drawing = form.resolveSibling(name);
            if (!Files.isRegularFile(drawing)) {
                continue;
            }
            try {
                FormDrawing.read(JSON.convertValue(parse(drawing), java.util.Map.class), fields);
            } catch (IOException | IllegalArgumentException e) {
                return List.of("its drawing " + name + " cannot be used: " + e.getMessage());
            }
            break;
        }
        return List.of();
    }

    /**
     * The extensions a definition is written with.
     *
     * <p>Deliberately a copy of {@code DerivedIds.DEFINITION_EXTENSIONS} in the engine's shared
     * module, and not a reference to it: a Maven plugin runs inside the build's own classloader,
     * and that module brings Spring, Flyway and the messaging stack with it — a dependency this
     * has no business having. <b>The two lists have to move together.</b> They already failed to
     * once: this one was missing {@code .ec}, {@code .ecform} and {@code .ecrule}, which are what
     * the graph editor and both IDE plugins write, so pointing the validator at a real repository
     * of definitions found nothing and passed.
     *
     * <p>The compound workflow suffixes ({@code .workflow.yaml}, {@code .workflow.yml}) would match
     * through {@code .yaml}/{@code .yml} anyway; they are listed so the two lists stay the same list.
     */
    private static final List<String> DEFINITION_EXTENSIONS =
            List.of(".workflow.yaml", ".workflow.yml", ".form.yaml", ".form.yml", ".task.yaml", ".task.yml",
                    ".connector.yaml", ".connector.yml", ".rule.yaml", ".rule.yml",
                    ".ec", ".ecform", ".ecrule", ".ectask", ".ecconnector", ".json", ".yaml", ".yml");

    static boolean declaresOtherKind(Path file, SpecValidator.Kind kind) {
        io.mateu.workflow.analysis.EcFileKinds.Kind own;
        try {
            own = io.mateu.workflow.analysis.EcFileKinds.Kind.valueOf(kind.name());
        } catch (IllegalArgumentException notAFileKind) {
            return false;
        }
        return io.mateu.workflow.analysis.EcFileKinds.declaresOtherKind(file.getFileName().toString(), own);
    }

    static boolean isDefinitionFile(Path path) {
        String name = path.getFileName().toString().toLowerCase();
        return DEFINITION_EXTENSIONS.stream().anyMatch(name::endsWith)
                && !FormDrawing.isDrawing(name)
                && !io.mateu.workflow.analysis.ScheduleRules.isCronFileName(name)
                && !io.mateu.workflow.analysis.EventTriggerRules.isEventFileName(name);
    }

    /**
     * Validates the event-trigger files under the workflows directory and checks that each entry names
     * a workflow defined there — what the engine would otherwise only log, and skip, at import.
     */
    private int validateEventFiles(SpecValidator validator, List<String> failures) throws MojoExecutionException {
        if (workflowsDirectory == null || !workflowsDirectory.isDirectory()) {
            return 0;
        }
        Path root = workflowsDirectory.toPath();
        List<Path> eventFiles;
        try (Stream<Path> walk = Files.walk(root)) {
            eventFiles = walk.filter(Files::isRegularFile)
                    .filter(p -> io.mateu.workflow.analysis.EventTriggerRules.isEventFileName(p.toString()))
                    .sorted()
                    .toList();
        } catch (IOException e) {
            throw new MojoExecutionException("Could not scan " + root, e);
        }
        if (eventFiles.isEmpty()) {
            return 0;
        }
        java.util.Set<String> workflowIds = definitionIds(root);
        for (Path file : eventFiles) {
            JsonNode document;
            try {
                document = parse(file);
            } catch (IOException e) {
                failures.add(file + ": could not parse (" + e.getMessage() + ")");
                continue;
            }
            List<String> violations = new ArrayList<>(document == null || document.isMissingNode()
                    ? List.of() : validator.validate(SpecValidator.Kind.EVENTS, document));
            List<JsonNode> entries = SpecValidator.eventEntries(document);
            for (int i = 0; i < entries.size(); i++) {
                JsonNode workflow = entries.get(i).get("workflow");
                if (workflow != null && workflow.isTextual() && !workflow.asText().isBlank()
                        && !workflowIds.contains(workflow.asText().trim())) {
                    violations.add("entry " + i + ": unknown workflow '" + workflow.asText()
                            + "' — no definition under " + root + " has that id");
                }
            }
            if (violations.isEmpty()) {
                getLog().debug("Valid EVENTS: " + file);
            } else {
                failures.add(file + ":\n  - " + String.join("\n  - ", violations));
            }
        }
        return eventFiles.size();
    }

    /** The ids of the definitions under {@code root}, declared or derived, for cross-checking file entries. */
    private java.util.Set<String> definitionIds(Path root) throws MojoExecutionException {
        java.util.Set<String> workflowIds = new java.util.HashSet<>();
        for (Path file : listDefinitionFiles(root)) {
            try {
                JsonNode wf = parse(file);
                workflowIds.add(wf.hasNonNull("id") && !wf.get("id").asText().isBlank()
                        ? wf.get("id").asText() : derivedId(root, file));
            } catch (IOException e) {
                // reported by the definition pass
            }
        }
        return workflowIds;
    }

    /**
     * Validates the schedule files under the workflows directory and checks that each entry names a
     * workflow defined there — what the engine would otherwise only log, and skip, at import.
     */
    private int validateCronFiles(SpecValidator validator, List<String> failures) throws MojoExecutionException {
        if (workflowsDirectory == null || !workflowsDirectory.isDirectory()) {
            return 0;
        }
        Path root = workflowsDirectory.toPath();
        List<Path> cronFiles;
        try (Stream<Path> walk = Files.walk(root)) {
            cronFiles = walk.filter(Files::isRegularFile)
                    .filter(p -> io.mateu.workflow.analysis.ScheduleRules.isCronFileName(p.toString()))
                    .sorted()
                    .toList();
        } catch (IOException e) {
            throw new MojoExecutionException("Could not scan " + root, e);
        }
        if (cronFiles.isEmpty()) {
            return 0;
        }
        java.util.Set<String> workflowIds = definitionIds(root);
        for (Path file : cronFiles) {
            JsonNode document;
            try {
                document = parse(file);
            } catch (IOException e) {
                failures.add(file + ": could not parse (" + e.getMessage() + ")");
                continue;
            }
            List<String> violations = new ArrayList<>(document == null || document.isMissingNode()
                    ? List.of() : validator.validate(SpecValidator.Kind.CRON, document));
            List<JsonNode> entries = SpecValidator.cronEntries(document);
            for (int i = 0; i < entries.size(); i++) {
                JsonNode workflow = entries.get(i).get("workflow");
                if (workflow != null && workflow.isTextual() && !workflow.asText().isBlank()
                        && !workflowIds.contains(workflow.asText().trim())) {
                    violations.add("entry " + i + ": unknown workflow '" + workflow.asText()
                            + "' — no definition under " + root + " has that id");
                }
            }
            if (violations.isEmpty()) {
                getLog().debug("Valid CRON: " + file);
            } else {
                failures.add(file + ":\n  - " + String.join("\n  - ", violations));
            }
        }
        return cronFiles.size();
    }

    /**
     * The id the engine derives for a definition that declares none: its path relative to the
     * directory, definition extensions stripped (repeatedly), separators turned into dots — a copy of
     * {@code DerivedIds.forFile}, for the reason {@link #DEFINITION_EXTENSIONS} is one.
     */
    static String derivedId(Path root, Path file) {
        String relative = root.relativize(file).toString().replace('\\', '/');
        for (boolean stripped = true; stripped; ) {
            stripped = false;
            for (String extension : DEFINITION_EXTENSIONS) {
                if (relative.length() > extension.length() && relative.endsWith(extension)) {
                    relative = relative.substring(0, relative.length() - extension.length());
                    stripped = true;
                }
            }
        }
        return relative.replace('/', '.');
    }

    /**
     * Reads a definition, whatever it is written in.
     *
     * <p>Everything but {@code .json} goes to the YAML parser, which reads JSON too — YAML is a
     * superset of it. That is the same rule {@code ImportFormsFromDirectoryUseCase} follows, and it
     * is what keeps a new extension from needing a decision here: an {@code .ec} holding JSON and
     * an {@code .ec} holding YAML both parse, which is exactly what the editors produce.
     */
    private static JsonNode parse(Path file) throws IOException {
        String name = file.getFileName().toString().toLowerCase();
        ObjectMapper mapper = name.endsWith(".json") ? JSON : YAML;
        return mapper.readTree(file.toFile());
    }

    /**
     * Cross-file task checks the per-document schema pass cannot make: an id must belong to exactly
     * one group, no two files may define the same {@code id@version}, and every {@code task} an
     * ACTION step references must exist (with the pinned version, if one is given).
     *
     * <p>TODO: also check that a referenced task's {@code required} inputs are reachable in the
     * graph — start variables, branch and JOIN paths. Deferred (documented in the plugin reference)
     * because it needs the same dataflow analysis the engine does at runtime.
     */
    private void crossCheckTasks(List<String> failures) throws MojoExecutionException {
        var versionsById = new java.util.LinkedHashMap<String, java.util.Set<Integer>>();
        var groupsById = new java.util.LinkedHashMap<String, java.util.Set<String>>();
        if (tasksDirectory != null && tasksDirectory.isDirectory()) {
            for (Path file : listDefinitionFiles(tasksDirectory.toPath())) {
                JsonNode doc;
                try {
                    doc = parse(file);
                } catch (IOException e) {
                    continue; // the schema pass already reported the parse failure
                }
                if (!doc.has("id") || !doc.has("version") || !doc.has("group")) {
                    continue;
                }
                String id = doc.get("id").asText();
                int version = doc.get("version").asInt();
                String group = doc.get("group").asText();
                if (!versionsById.computeIfAbsent(id, k -> new java.util.LinkedHashSet<>()).add(version)) {
                    failures.add(file + ": duplicate task '" + id + "@" + version
                            + "' — another file already defines that id and version.");
                }
                groupsById.computeIfAbsent(id, k -> new java.util.LinkedHashSet<>()).add(group);
            }
        }
        groupsById.forEach((id, groups) -> {
            if (groups.size() > 1) {
                failures.add("Task '" + id + "' is declared in more than one group " + groups
                        + " — an id belongs to exactly one group.");
            }
        });

        if (validateWorkflows && workflowsDirectory != null && workflowsDirectory.isDirectory()) {
            for (Path file : listDefinitionFiles(workflowsDirectory.toPath())) {
                JsonNode wf;
                try {
                    wf = parse(file);
                } catch (IOException e) {
                    continue;
                }
                JsonNode steps = wf.get("steps");
                if (steps == null || !steps.isArray()) {
                    continue;
                }
                for (JsonNode step : steps) {
                    JsonNode taskNode = step.get("task");
                    if (taskNode == null || !taskNode.isTextual() || taskNode.asText().isBlank()) {
                        continue;
                    }
                    String stepId = step.hasNonNull("id") ? step.get("id").asText() : "?";
                    String ref = taskNode.asText().trim();
                    int at = ref.indexOf('@');
                    String id = at >= 0 ? ref.substring(0, at) : ref;
                    var versions = versionsById.get(id);
                    if (versions == null) {
                        failures.add(file + ": step '" + stepId + "' references unknown task '" + ref + "'.");
                    } else if (at >= 0) {
                        try {
                            int v = Integer.parseInt(ref.substring(at + 1));
                            if (!versions.contains(v)) {
                                failures.add(file + ": step '" + stepId + "' references task version '" + ref
                                        + "' which does not exist (known versions: " + versions + ").");
                            }
                        } catch (NumberFormatException e) {
                            failures.add(file + ": step '" + stepId + "' has a malformed task reference '" + ref + "'.");
                        }
                    }
                }
            }
        }
    }
}
