package io.mateu.workflow.integration.specs;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.analysis.ConnectorRules;
import io.mateu.workflow.analysis.HttpCallRules;
import io.mateu.workflow.application.out.WorkflowDefinitionExpander;
import io.mateu.workflow.connectorgen.GenerationException;
import io.mateu.workflow.connectorgen.GenerationOptions;
import io.mateu.workflow.connectorgen.OpenApiConnectorGenerator;
import io.mateu.workflow.connectorgen.OpenApiSpec;
import io.mateu.workflow.domain.aggregates.HttpCall;
import io.mateu.workflow.domain.aggregates.Step;
import io.mateu.workflow.domain.aggregates.StepType;
import io.mateu.workflow.domain.aggregates.WorkflowDefinition;
import io.mateu.workflow.integration.connectors.Connector;
import io.mateu.workflow.integration.connectors.ConnectorExpansion;
import io.mateu.workflow.integration.connectors.ConnectorParser;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Expands every HTTP_CALL step that names an OpenAPI operation into the plain request it stands for, when the
 * definition is imported:
 * <pre>
 *   http:
 *     openapi: specs/rumbo.yaml          # or an https URL
 *     operationId: crearReserva
 *     input: { hotel: "${hotel}", noches: "${noches}" }
 *     output: { localizador: body.locator }
 * </pre>
 * The document is turned into a one-operation connector by the same generator as {@code generate-connector}, and
 * the step is expanded exactly as a connector step is ({@code ConnectorResolver}): the request is the operation's
 * method, server URL (or the step's {@code connection}) + path, query, headers and body, templated over
 * {@code input}, whose names are the operation's parameters and body properties; the step's {@code auth},
 * {@code output}, {@code successStatus}, {@code retryOn}, {@code errorWhen} and {@code errors} are kept, and
 * {@code output} values may name the response's top-level properties. What is checked on import: the operation
 * exists, every required input is given and no unknown one is, literal values fit their types, and an output that
 * reads {@code body.a.b} reads a property the operation's 2xx JSON response declares (when it declares them).
 *
 * <p>The step keeps {@code openapi} and {@code operationId}, and gains {@code openapiSha256}, the document's hash —
 * an edited document is a new definition version, an untouched one is not.
 */
public class OpenApiStepResolver implements WorkflowDefinitionExpander {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String CONNECTOR_ID = "openapi";
    private static final Pattern BODY_PATH = Pattern.compile("body((?:\\.[A-Za-z_][A-Za-z0-9_]*)+)");

    private final SpecResolver specs;

    public OpenApiStepResolver(SpecResolver specs) {
        this.specs = specs;
    }

    @Override
    public WorkflowDefinition expand(WorkflowDefinition definition) {
        if (definition == null || definition.steps() == null || !anyOpenApi(definition.steps())) {
            return definition;
        }
        return definition.withSteps(definition.steps().stream().map(step -> expandStep(definition, step)).toList());
    }

    private static boolean anyOpenApi(List<Step> steps) {
        return steps != null && steps.stream().anyMatch(step -> step != null
                && (step.http() != null && step.http().openapi() != null || anyOpenApi(step.steps())));
    }

    private Step expandStep(WorkflowDefinition definition, Step original) {
        final Step step = original.steps() == null || original.steps().isEmpty() ? original
                : original.withSteps(original.steps().stream().map(inner -> expandStep(definition, inner)).toList());
        if (!StepType.HTTP_CALL.equals(step.type()) || step.http() == null || step.http().openapi() == null) {
            return step;
        }
        var expanded = expandHttp(step.http(), "Step '" + step.id() + "' in workflow '" + definition.id() + "'");
        return expanded == step.http() ? step : step.withHttp(expanded);
    }

    /** An http block that names an OpenAPI operation, expanded; {@code http} itself when it already is. */
    public HttpCall expandHttp(HttpCall http, String where) {
        @SuppressWarnings("unchecked")
        Map<String, Object> asMap = JSON.convertValue(http, Map.class);
        if (!HttpCallRules.isUnexpandedOpenApi(asMap)) {
            return http;
        }
        var problems = new ArrayList<>(HttpCallRules.problems(asMap, where, true));
        if (!problems.isEmpty()) {
            throw new IllegalStateException(String.join(" ", problems));
        }
        var resolved = specs.resolve(http.openapi(), "OpenAPI", where);
        var operationId = http.operationId().trim();
        Connector connector;
        String name;
        try {
            var options = GenerationOptions.defaults().withId(CONNECTOR_ID).withOperations(Set.of(operationId))
                    .withIncludeDeprecated(true);
            if (http.connection() != null && !http.connection().isBlank()) {
                // The step's connection gives the base URL: the document need not list a server.
                options = options.withBaseUrl("https://connection.invalid");
            }
            var generated = OpenApiConnectorGenerator.generate(new OpenApiSpec(resolved.document(), resolved.source(),
                    null), options);
            connector = ConnectorParser.parse(generated.text(), resolved.source());
            name = connector.operations().keySet().iterator().next();
        } catch (GenerationException e) {
            throw new IllegalStateException(where + ": OpenAPI operation '" + operationId + "' of " + http.openapi()
                    + ": " + e.getMessage(), e);
        }
        var operation = connector.operations().get(name);
        var reference = ConnectorRules.reference(CONNECTOR_ID + "/" + name);
        asMap.put("operation", CONNECTOR_ID + "/" + name);
        @SuppressWarnings("unchecked")
        Map<String, Object> connectorMap = JSON.convertValue(connector, Map.class);
        ConnectorRules.useProblems(asMap, connectorMap, where).forEach(problem -> problems.add(problem
                .replace("operation '" + CONNECTOR_ID + "/" + name + "'", "OpenAPI operation '" + operationId + "'")));
        problems.addAll(outputProblems(resolved.document(), operationId, http.output(), operation, where));
        if (!problems.isEmpty()) {
            throw new IllegalStateException(String.join(" ", problems).trim());
        }
        var expanded = ConnectorExpansion.expanded(http, connector, reference, operation);
        var title = titleOf(resolved.document(), resolved.source()) + " · "
                + (operation.title() != null && !operation.title().isBlank() ? operation.title() : operationId);
        return expanded.fromOpenApi(http.openapi(), operationId, resolved.sha256(), title);
    }

    private static String titleOf(JsonNode document, String source) {
        var title = document.path("info").path("title").asText("");
        return title.isBlank() ? source : title;
    }

    /**
     * An output that reads {@code body.a.b} must read what the operation's 2xx JSON response declares, when the
     * response schema lists properties; a value that names one of the operation's outputs is that output.
     */
    static List<String> outputProblems(JsonNode document, String operationId, Map<String, String> output,
                                       Connector.Operation operation, String where) {
        var problems = new ArrayList<String>();
        if (output == null || output.isEmpty()) {
            return problems;
        }
        var schema = responseSchema(document, operationId);
        if (schema == null) {
            return problems;
        }
        var declared = operation.output() == null ? Map.<String, Connector.Output>of() : operation.output();
        output.forEach((variable, expression) -> {
            if (expression == null || declared.containsKey(expression.trim())) {
                return;
            }
            var matcher = BODY_PATH.matcher(expression.trim());
            if (!matcher.matches()) {
                return; // any other JEXL over {status, headers, body} is the author's business
            }
            var node = schema;
            var walked = new StringBuilder("body");
            for (var property : matcher.group(1).substring(1).split("\\.")) {
                node = resolve(document, node);
                var properties = node.path("properties");
                var extra = node.path("additionalProperties");
                boolean open = !properties.isObject() || node.has("allOf") || node.has("oneOf") || node.has("anyOf")
                        // Declared properties are taken as the response's, unless more are explicitly allowed.
                        || !extra.isMissingNode() && !(extra.isBoolean() && !extra.asBoolean());
                if (open) {
                    return; // open or composed: nothing to check against
                }
                if (!properties.has(property)) {
                    problems.add(where + " output '" + variable + "' reads " + walked + "." + property
                            + ", which the response of OpenAPI operation '" + operationId + "' does not declare (it has "
                            + iterable(properties.fieldNames()) + ").");
                    return;
                }
                walked.append('.').append(property);
                node = properties.path(property);
            }
        });
        return problems;
    }

    /** The JSON schema of the operation's first 2xx response, $refs resolved at the top; null when none. */
    static JsonNode responseSchema(JsonNode document, String operationId) {
        var paths = document.path("paths");
        for (var path : iterable(paths.fieldNames())) {
            var item = paths.path(path);
            for (var method : iterable(item.fieldNames())) {
                var op = item.path(method);
                if (!operationId.equals(op.path("operationId").asText(null))) {
                    continue;
                }
                var responses = op.path("responses");
                for (var status : iterable(responses.fieldNames())) {
                    if (!status.startsWith("2")) {
                        continue;
                    }
                    var content = resolve(document, responses.path(status)).path("content");
                    for (var mediaType : iterable(content.fieldNames())) {
                        if (mediaType.contains("json")) {
                            var schema = content.path(mediaType).path("schema");
                            return schema.isMissingNode() ? null : resolve(document, schema);
                        }
                    }
                }
                return null;
            }
        }
        return null;
    }

    /** A local {@code $ref} ({@code #/components/...}) followed, up to a few hops. */
    static JsonNode resolve(JsonNode document, JsonNode node) {
        for (int hop = 0; hop < 10 && node != null && node.has("$ref"); hop++) {
            var ref = node.path("$ref").asText("");
            if (!ref.startsWith("#/")) {
                return node;
            }
            node = document.at(ref.substring(1));
        }
        return node;
    }

    private static List<String> iterable(java.util.Iterator<String> names) {
        var list = new ArrayList<String>();
        names.forEachRemaining(list::add);
        return list;
    }
}
