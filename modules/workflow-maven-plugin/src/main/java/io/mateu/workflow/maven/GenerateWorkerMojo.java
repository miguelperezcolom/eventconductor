package io.mateu.workflow.maven;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import io.mateu.workflow.codegen.WorkerGenerator;
import io.mateu.workflow.codegen.WorkerSpec;
import io.mateu.workflow.codegen.WorkerTarget;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;

/**
 * Generates a worker project for one task contract, in any language the generator knows — the same output
 * the IDEs and the console give (worker-codegen's {@link WorkerGenerator}):
 *
 * <pre>
 * mvn io.mateu.workflow:workflow-maven-plugin:generate-worker \
 *     -Deventconductor.worker.contract=tasks/reservar-habitacion.ectask.yaml \
 *     -Deventconductor.worker.target=java-http -Deventconductor.worker.outputDirectory=workers/rooms
 * </pre>
 *
 * Targets: spring-module, spring-service, java-http, quarkus, micronaut, java-embedded, java-kafka, python,
 * typescript. Run it again after a contract change: generated files are rewritten, while the starter files —
 * the handler, its test, the build file — are yours once written and are left alone unless {@code force}.
 * A one-off, run by hand (no default phase, no project needed).
 */
@Mojo(name = "generate-worker", requiresProject = false, threadSafe = true)
public class GenerateWorkerMojo extends AbstractMojo {

    /** The task contract ({@code .ectask.yaml}, {@code .ectask}, JSON or YAML). */
    @Parameter(property = "eventconductor.worker.contract", required = true)
    private File contract;

    /** What to generate: java-http, quarkus, micronaut, java-embedded, java-kafka, python, typescript, spring-module or spring-service. */
    @Parameter(property = "eventconductor.worker.target", required = true)
    private String target;

    /** Where the project is written; by default {@code <contract id>-<target>} in the working directory. */
    @Parameter(property = "eventconductor.worker.outputDirectory")
    private File outputDirectory;

    @Parameter(property = "eventconductor.worker.groupId")
    private String groupId;

    @Parameter(property = "eventconductor.worker.artifactId")
    private String artifactId;

    @Parameter(property = "eventconductor.worker.package")
    private String basePackage;

    /** The EventConductor version a Java project depends on; by default this plugin's. */
    @Parameter(property = "eventconductor.worker.ecVersion", defaultValue = "${plugin.version}")
    private String ecVersion;

    /** How a Python or TypeScript project depends on its SDK (a version range, a path, {@code file:…}). */
    @Parameter(property = "eventconductor.worker.sdk")
    private String sdk;

    /** A workflow that uses the task, copied in as the project's test fixture and to try the worker with. */
    @Parameter(property = "eventconductor.worker.workflow")
    private File workflow;

    /** Rewrite the starter files too (the handler and its test may hold your code). */
    @Parameter(property = "eventconductor.worker.force", defaultValue = "false")
    private boolean force;

    @Override
    public void execute() throws MojoExecutionException, MojoFailureException {
        WorkerTarget workerTarget;
        try {
            workerTarget = WorkerTarget.of(target);
        } catch (IllegalArgumentException e) {
            throw new MojoFailureException(e.getMessage());
        }
        String source;
        JsonNode parsed;
        try {
            source = Files.readString(contract.toPath(), StandardCharsets.UTF_8);
            parsed = new YAMLMapper().readTree(source);
        } catch (IOException e) {
            throw new MojoFailureException("Could not read the task contract " + contract + ": " + e.getMessage(), e);
        }
        if (parsed == null || !parsed.hasNonNull("id")) {
            throw new MojoFailureException(contract + " is not a task contract (no id).");
        }
        String workflowSource = null;
        if (workflow != null) {
            try {
                workflowSource = Files.readString(workflow.toPath(), StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new MojoFailureException("Could not read the workflow " + workflow + ": " + e.getMessage(), e);
            }
        }
        var spec = new WorkerSpec(workerTarget, parsed, source, groupId, artifactId, basePackage,
                ecVersion == null || ecVersion.contains("${") ? null : ecVersion, sdk, workflowSource,
                workflow == null ? null : workflow.getName());
        var out = outputDirectory != null ? outputDirectory.toPath()
                : Path.of(parsed.get("id").asText() + "-" + workerTarget.id());
        var written = 0;
        var kept = 0;
        try {
            for (var file : new WorkerGenerator().generate(spec).files()) {
                var path = out.resolve(file.path()).normalize();
                if (!path.startsWith(out.normalize())) {
                    throw new MojoFailureException("Refusing to write outside " + out + ": " + file.path());
                }
                if (file.starter() && Files.exists(path) && !force) {
                    kept++;
                    continue;
                }
                Files.createDirectories(path.getParent());
                Files.writeString(path, file.content(), StandardCharsets.UTF_8);
                written++;
            }
        } catch (IOException e) {
            throw new MojoExecutionException("Could not write the worker project: " + e.getMessage(), e);
        }
        getLog().info("Wrote " + written + " file(s) of the " + workerTarget.label() + " worker for "
                + parsed.get("id").asText() + " to " + out + (kept > 0 ? " (kept " + kept + " of yours: -Deventconductor.worker.force=true rewrites them)" : "") + ".");
    }
}
