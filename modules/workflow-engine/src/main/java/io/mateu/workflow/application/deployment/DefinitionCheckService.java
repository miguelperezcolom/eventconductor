package io.mateu.workflow.application.deployment;

import io.mateu.workflow.application.usecases.directoryimport.ImportWorkflowDefinitionsFromDirectoryUseCase;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Arrays;
import java.util.List;

/**
 * Says whether a workflow definition would be accepted, without storing it: the checks are those of an import
 * ({@link ImportWorkflowDefinitionsFromDirectoryUseCase#checkDocument}), so what passes here is what imports.
 */
@Service
@RequiredArgsConstructor
public class DefinitionCheckService {

    private static final String SOURCE = "the definition";

    private final ImportWorkflowDefinitionsFromDirectoryUseCase importer;

    /** {@code problems} are why it would be refused; {@code warnings} would not stop it. */
    public record Check(boolean valid, List<String> problems, List<String> warnings) {}

    public Check check(String document) {
        if (document == null || document.isBlank()) {
            return refused("The definition is empty: send its YAML or JSON.");
        }
        try {
            var node = DefinitionDeploymentService.parse(document);
            if (!node.isObject() || !node.has("name") || !node.has("steps")) {
                return refused("Not a workflow definition: it needs at least name and steps.");
            }
            if (node.path("id").isTextual() && !node.path("id").asText().isBlank()) {
                DefinitionDeploymentService.checkId(node.path("id").asText().trim());
            }
            var definition = importer.checkDocument(node, SOURCE, () -> "unnamed");
            return new Check(true, List.of(), List.copyOf(definition.topologyWarnings()));
        } catch (RuntimeException e) {
            return refused(e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    /** One problem per line, without the line that only says there are some. */
    private static Check refused(String message) {
        var lines = Arrays.stream(message.split("\\R")).map(String::strip).filter(line -> !line.isEmpty()).toList();
        var problems = lines.size() > 1 && lines.get(0).endsWith("is invalid:") ? lines.subList(1, lines.size()) : lines;
        return new Check(false, problems, List.of());
    }
}
