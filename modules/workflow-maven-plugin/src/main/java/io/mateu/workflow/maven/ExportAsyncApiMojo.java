package io.mateu.workflow.maven;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import io.mateu.workflow.analysis.AsyncApiExporter;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Writes the AsyncAPI 3.0 document of every workflow definition under {@code workflowsDirectory} to
 * {@code outputDirectory/<id>.asyncapi.yaml}: what each workflow publishes, what starts it, what it waits for and
 * the tasks it dispatches (their input from the task contracts under {@code tasksDirectory}).
 *
 * <pre>
 * mvn io.mateu.workflow:workflow-maven-plugin:export-asyncapi
 * </pre>
 *
 * An event, wait or trigger that leaves its destination and type to an AsyncAPI document it names is exported as a
 * reference to that document's operation. The engine's {@code GET /workflow/api/definitions/{id}/asyncapi} exports
 * a deployed definition, with them filled in.
 */
@Mojo(name = "export-asyncapi", defaultPhase = LifecyclePhase.PROCESS_RESOURCES, threadSafe = true)
public class ExportAsyncApiMojo extends AbstractMojo {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final YAMLMapper YAML = new YAMLMapper();

    @Parameter(defaultValue = "${project.basedir}/src/main/resources/workflows")
    File workflowsDirectory;

    @Parameter(defaultValue = "${project.basedir}/src/main/resources/tasks")
    File tasksDirectory;

    @Parameter(property = "eventconductor.asyncapi.outputDirectory", defaultValue = "${project.build.directory}/asyncapi")
    File outputDirectory;

    /** Only this workflow (its id). */
    @Parameter(property = "eventconductor.asyncapi.workflow")
    String workflow;

    @Override
    public void execute() throws MojoExecutionException {
        if (workflowsDirectory == null || !workflowsDirectory.isDirectory()) {
            getLog().info("No workflows directory (" + workflowsDirectory + "): nothing to export.");
            return;
        }
        try {
            var tasks = taskInputs();
            var written = 0;
            for (var file : files(workflowsDirectory.toPath())) {
                var definition = read(file);
                if (definition == null || !(definition.get("steps") instanceof List<?>) || definition.get("id") == null) continue;
                var id = String.valueOf(definition.get("id"));
                if (workflow != null && !workflow.isBlank() && !workflow.equals(id)) continue;
                var document = AsyncApiExporter.export(definition, tasks::get);
                Files.createDirectories(outputDirectory.toPath());
                var target = outputDirectory.toPath().resolve(id.replaceAll("[^A-Za-z0-9._-]", "_") + ".asyncapi.yaml");
                Files.writeString(target, YAML.writeValueAsString(document));
                getLog().info("AsyncAPI of '" + id + "': " + target);
                written++;
            }
            if (written == 0) getLog().info("No workflow definitions to export under " + workflowsDirectory + ".");
        } catch (IOException error) {
            throw new MojoExecutionException("Could not export AsyncAPI: " + error.getMessage(), error);
        }
    }

    /** Task input schemas by id, {@code id@version} (the highest version for the bare id) and topic. */
    @SuppressWarnings("unchecked")
    Map<String, Map<String, Object>> taskInputs() throws IOException {
        var inputs = new HashMap<String, Map<String, Object>>();
        var versions = new HashMap<String, Integer>();
        if (tasksDirectory == null || !tasksDirectory.isDirectory()) return inputs;
        for (var file : files(tasksDirectory.toPath())) {
            var contract = read(file);
            if (contract == null || contract.get("id") == null) continue;
            var id = String.valueOf(contract.get("id"));
            var version = contract.get("version") instanceof Number n ? n.intValue() : 1;
            var schema = AsyncApiExporter.taskInputSchema(contract.get("input") instanceof Map<?, ?> m ? (Map<String, ?>) m : Map.of());
            inputs.put(id + "@" + version, schema);
            if (version >= versions.getOrDefault(id, Integer.MIN_VALUE)) {
                versions.put(id, version);
                inputs.put(id, schema);
                if (contract.get("topic") != null) inputs.put(String.valueOf(contract.get("topic")), schema);
            }
        }
        return inputs;
    }

    private static List<Path> files(Path root) throws IOException {
        try (Stream<Path> walk = Files.walk(root)) {
            return walk.filter(Files::isRegularFile).filter(ValidateMojo::isDefinitionFile).sorted().toList();
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> read(Path file) {
        try {
            var name = file.getFileName().toString().toLowerCase();
            var value = (name.endsWith(".json") ? JSON : YAML).readValue(file.toFile(), Object.class);
            if (!(value instanceof Map<?, ?> map) || map.containsKey("asyncapi") || map.containsKey("openapi")) return null;
            return (Map<String, Object>) map;
        } catch (IOException notADefinition) {
            return null;
        }
    }
}
