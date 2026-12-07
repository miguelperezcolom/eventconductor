package io.mateu.workflow.integration.connectors;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

/**
 * What MCP and REST say about the connectors: summaries to choose one, and an operation described well enough to
 * write the step that uses it — never more than the files hold (a connector holds no secret).
 */
public class ConnectorCatalog {

    private final ConnectorRegistry registry;

    public ConnectorCatalog(ConnectorRegistry registry) {
        this.registry = registry;
    }

    public record OperationSummary(String name, String title, String method, String path) {
    }

    public record ConnectorSummary(String id, int version, String ref, String title, String description, String baseUrl,
                                   List<String> authTypes, List<String> scopes, List<OperationSummary> operations) {
    }

    /** An operation, with a step that uses it: what an author (or an assistant) copies into a definition. */
    public record OperationDescription(String operation, String connectorTitle, String title, String description,
                                       String method, String url, Map<String, Connector.Input> input,
                                       Map<String, Connector.Output> output, String errorWhen,
                                       Map<String, io.mateu.workflow.domain.aggregates.HttpCall.NamedError> errors,
                                       List<String> authTypes, Map<String, Object> exampleStep) {
    }

    /** The latest version of every connector; with {@code allVersions}, every version. */
    public List<ConnectorSummary> list(boolean allVersions) {
        return (allVersions ? registry.findAll() : registry.latest()).stream().map(ConnectorCatalog::summary).toList();
    }

    /** One connector: {@code version} null means the latest. */
    public Connector get(String id, Integer version) {
        return (version == null ? registry.findLatest(id) : registry.find(id, version))
                .orElseThrow(() -> new NoSuchElementException("No connector '" + id
                        + (version == null ? "" : "@" + version) + "'."));
    }

    public OperationDescription describe(String id, Integer version, String operationName) {
        var connector = get(id, version);
        var operation = connector.operations().get(operationName);
        if (operation == null) {
            throw new NoSuchElementException("Connector " + connector.ref() + " has no operation '" + operationName
                    + "' (it has " + connector.operations().keySet() + ").");
        }
        var example = new LinkedHashMap<String, Object>();
        example.put("id", "call-" + connector.id());
        example.put("type", "HTTP_CALL");
        example.put("name", operation.displayTitle(operationName));
        var http = new LinkedHashMap<String, Object>();
        http.put("operation", connector.id() + "/" + operationName);
        if (connector.auth() != null && connector.auth().types() != null && !connector.auth().types().isEmpty()) {
            http.put("auth", Map.of("credential", "<a stored credential of type " + connector.auth().types() + ">"));
        }
        var inputs = new LinkedHashMap<String, Object>();
        if (operation.input() != null) {
            operation.input().forEach((name, spec) -> {
                if (spec != null && Boolean.TRUE.equals(spec.required())) {
                    inputs.put(name, "${" + name + "}");
                }
            });
        }
        http.put("input", inputs);
        example.put("http", http);
        var authTypes = connector.auth() == null || connector.auth().types() == null ? List.<String>of()
                : connector.auth().types();
        return new OperationDescription(connector.ref() + "/" + operationName, connector.displayTitle(),
                operation.displayTitle(operationName), operation.description(),
                operation.method() == null ? "GET" : operation.method().toUpperCase(),
                connector.baseUrl() + (operation.path() == null ? "" : operation.path()),
                operation.input(), operation.output(), operation.errorWhen(), operation.errors(), authTypes, example);
    }

    public List<ConnectorRegistry.LoadFailure> failures() {
        return registry.failures();
    }

    private static ConnectorSummary summary(Connector connector) {
        var operations = new ArrayList<OperationSummary>();
        if (connector.operations() != null) {
            connector.operations().forEach((name, operation) -> operations.add(new OperationSummary(name,
                    operation.displayTitle(name), operation.method() == null ? "GET" : operation.method().toUpperCase(),
                    operation.path())));
        }
        var auth = connector.auth();
        return new ConnectorSummary(connector.id(), connector.version(), connector.ref(), connector.displayTitle(),
                connector.description(), connector.baseUrl(),
                auth == null || auth.types() == null ? List.of() : auth.types(),
                auth == null || auth.scopes() == null ? List.of() : auth.scopes(), operations);
    }
}
