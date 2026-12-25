package io.mateu.workflow.integration.connectors;

import io.mateu.workflow.security.console.ConsoleAccess;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The connectors as the workflow editor needs them — each operation's inputs and outputs, so its panel maps
 * them — at {@code GET /api/workflow-connectors}, beside the agent catalogue the editor already reads.
 *
 * <p>Same origin as the console and under the console's access rule ({@link ConsoleAccess}): a browser cannot
 * send the engine's api key, so the {@code /workflow/api/connectors} listing is not for it. No credential, no
 * secret is in a connector; base URLs and headers are left out anyway, being of no use to the editor.
 */
@RestController
public class ConnectorEditorCatalogueController {

    private final ConnectorRegistry registry;
    private final ObjectProvider<ConsoleAccess> access;
    private final Environment environment;

    public ConnectorEditorCatalogueController(ConnectorRegistry registry, ObjectProvider<ConsoleAccess> access,
                                              Environment environment) {
        this.registry = registry;
        this.access = access;
        this.environment = environment;
    }

    public record Operation(String name, String title, String description, String method, String path,
                            Map<String, Connector.Input> input, Map<String, Connector.Output> output) {
    }

    public record Entry(String id, int version, String title, String description, List<String> authTypes,
                        List<Operation> operations) {
    }

    @GetMapping("/api/workflow-connectors")
    public List<Entry> list() {
        var guard = access.getIfAvailable();
        boolean allowed = guard != null ? guard.allowsCurrentRequest()
                : environment.getProperty(ConsoleAccess.ALLOW_ANONYMOUS, Boolean.class, false);
        if (!allowed) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ConsoleAccess.REFUSED);
        }
        return registry.findAll().stream().map(ConnectorEditorCatalogueController::entry).toList();
    }

    static Entry entry(Connector connector) {
        var operations = new java.util.ArrayList<Operation>();
        (connector.operations() == null ? Map.<String, Connector.Operation>of() : connector.operations())
                .forEach((name, op) -> operations.add(new Operation(name, op.title(), op.description(), op.method(),
                        op.path(), op.input() == null ? Map.of() : new LinkedHashMap<>(op.input()),
                        op.output() == null ? Map.of() : new LinkedHashMap<>(op.output()))));
        return new Entry(connector.id(), connector.version(), connector.title(), connector.description(),
                connector.auth() == null || connector.auth().types() == null ? List.of() : connector.auth().types(),
                operations);
    }
}
