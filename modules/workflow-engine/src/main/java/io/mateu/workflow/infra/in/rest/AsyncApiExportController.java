package io.mateu.workflow.infra.in.rest;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import io.mateu.workflow.analysis.AsyncApiExporter;
import io.mateu.workflow.application.out.ImportContext;
import io.mateu.workflow.application.out.TaskContractRepository;
import io.mateu.workflow.application.out.WorkflowDefinitionExpander;
import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.domain.aggregates.WorkflowDefinition;
import io.mateu.workflow.infra.config.MessageApiProperties;
import io.mateu.workflow.input.InputLimits;
import io.mateu.workflow.tasks.TaskContract;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The AsyncAPI 3.0 document of a workflow: the events it publishes, the events that start it and that it waits
 * for, and the tasks it dispatches to workers (their input from the imported task contracts). Read-only; the
 * engine API key applies as for the other {@code /workflow/api} endpoints.
 */
@RestController
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@RequestMapping("/workflow/api")
@Tag(name = "AsyncAPI export", description = "The AsyncAPI 3.0 document of a workflow definition.")
public class AsyncApiExportController {

    /** A definition as written, and the AsyncAPI/OpenAPI documents it names (location → text). */
    public record AsyncApiExportRequest(Map<String, Object> definition, Map<String, String> specs) {
    }

    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules()
            .enable(SerializationFeature.INDENT_OUTPUT);
    private static final YAMLMapper YAML = new YAMLMapper();

    private final WorkflowDefinitionRepository definitions;
    private final ObjectProvider<TaskContractRepository> tasks;
    private final ObjectProvider<WorkflowDefinitionExpander> expanders;
    private final MessageApiProperties access;

    public AsyncApiExportController(WorkflowDefinitionRepository definitions, ObjectProvider<TaskContractRepository> tasks,
                                    ObjectProvider<WorkflowDefinitionExpander> expanders, MessageApiProperties access) {
        this.definitions = definitions;
        this.tasks = tasks;
        this.expanders = expanders;
        this.access = access;
    }

    @GetMapping(value = "/definitions/{id}/asyncapi", produces = {MediaType.APPLICATION_JSON_VALUE, "application/yaml"})
    @Operation(summary = "The AsyncAPI 3.0 document of a deployed workflow definition",
            description = "format=yaml for YAML (default JSON).")
    public ResponseEntity<String> ofDeployed(
            @Parameter(hidden = true) @RequestHeader(value = "X-Api-Key", required = false) String apiKey,
            @PathVariable String id, @RequestParam(defaultValue = "json") String format) throws Exception {
        EngineApiAccess.verify(access, apiKey);
        var definition = definitions.findById(id).orElseThrow(() ->
                new ResponseStatusException(HttpStatus.NOT_FOUND, "No workflow definition '" + id + "'."));
        return render(export(JSON.convertValue(definition, Map.class)), format);
    }

    @PostMapping(value = "/asyncapi", produces = {MediaType.APPLICATION_JSON_VALUE, "application/yaml"})
    @Operation(summary = "The AsyncAPI 3.0 document of a workflow definition sent in the request",
            description = "The definition as written (its asyncapi/openapi references resolved against specs, as on"
                    + " import). Nothing is deployed. format=yaml for YAML (default JSON).")
    public ResponseEntity<String> ofDocument(
            @Parameter(hidden = true) @RequestHeader(value = "X-Api-Key", required = false) String apiKey,
            @RequestBody AsyncApiExportRequest body, @RequestParam(defaultValue = "json") String format) throws Exception {
        EngineApiAccess.verify(access, apiKey);
        if (body == null || body.definition() == null) throw new IllegalArgumentException("definition must be a workflow JSON object.");
        ObjectNode document = JSON.valueToTree(body.definition());
        InputLimits.checkText(document.toString(), "workflow definition");
        if (document.path("id").asText("").isBlank()) document.put("id", "workflow");
        var definition = JSON.treeToValue(document, WorkflowDefinition.class);
        var specs = body.specs() == null ? Map.<String, String>of() : body.specs();
        if (specs.size() > 20) throw new IllegalArgumentException("At most 20 specs can be attached.");
        specs.forEach((location, text) -> InputLimits.checkText(String.valueOf(text), "spec " + location));
        try {
            var unexpanded = definition;
            definition = ImportContext.with(ImportContext.attached(specs),
                    () -> WorkflowDefinitionExpander.expandAll(unexpanded, expanders.orderedStream()));
        } catch (IllegalStateException error) {
            throw new IllegalArgumentException(error.getMessage(), error);
        }
        return render(export(JSON.convertValue(definition, Map.class)), format);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> export(Map<?, ?> definition) {
        var repository = tasks.getIfAvailable();
        return AsyncApiExporter.export((Map<String, Object>) definition, reference -> {
            if (repository == null) return null;
            TaskContract contract;
            var at = reference.lastIndexOf('@');
            if (at > 0) {
                try {
                    contract = repository.find(reference.substring(0, at), Integer.parseInt(reference.substring(at + 1))).orElse(null);
                } catch (NumberFormatException notAVersion) {
                    contract = null;
                }
            } else {
                contract = repository.findLatest(reference).orElseGet(() -> repository.findAll().stream()
                        .filter(c -> reference.equals(c.topic()))
                        .max(Comparator.comparingInt(TaskContract::version)).orElse(null));
            }
            if (contract == null) return null;
            return AsyncApiExporter.taskInputSchema(JSON.convertValue(contract.input(), LinkedHashMap.class));
        });
    }

    private static ResponseEntity<String> render(Map<String, Object> document, String format) throws Exception {
        if ("yaml".equalsIgnoreCase(format)) {
            return ResponseEntity.ok().contentType(MediaType.parseMediaType("application/yaml")).body(YAML.writeValueAsString(document));
        }
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(JSON.writeValueAsString(document));
    }
}
