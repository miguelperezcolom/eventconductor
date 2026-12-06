package io.mateu.workflow.integration.connectors;

import io.mateu.workflow.infra.config.MessageApiProperties;
import io.mateu.workflow.infra.in.rest.EngineApiAccess;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.NoSuchElementException;

/**
 * The connectors over REST, read-only — {@code /workflow/api/connectors}. Same access rule as the rest of
 * {@code /workflow/api/**} ({@link EngineApiAccess}). Connectors are files: they are added by shipping one, not here.
 */
@RestController
@RequestMapping("/workflow/api/connectors")
@Tag(name = "Connectors", description = "Typed operations over HTTP APIs, expanded into HTTP_CALL steps on import.")
public class ConnectorRestController {

    private final ConnectorCatalog catalog;
    private final MessageApiProperties apiProperties;

    public ConnectorRestController(ConnectorCatalog catalog, MessageApiProperties apiProperties) {
        this.catalog = catalog;
        this.apiProperties = apiProperties;
    }

    @GetMapping
    @Operation(operationId = "listConnectors", summary = "Every connector (latest version of each, or all versions)")
    public List<ConnectorCatalog.ConnectorSummary> list(
            @Parameter(hidden = true) @RequestHeader(value = "X-Api-Key", required = false) String apiKey,
            @RequestParam(value = "allVersions", defaultValue = "false") boolean allVersions) {
        EngineApiAccess.verify(apiProperties, apiKey);
        return catalog.list(allVersions);
    }

    @GetMapping("/failures")
    @Operation(operationId = "listConnectorLoadFailures", summary = "Connector files that did not load, and why")
    public List<ConnectorRegistry.LoadFailure> failures(
            @Parameter(hidden = true) @RequestHeader(value = "X-Api-Key", required = false) String apiKey) {
        EngineApiAccess.verify(apiProperties, apiKey);
        return catalog.failures();
    }

    @GetMapping("/{id}")
    @Operation(operationId = "getConnector", summary = "A connector as loaded (the latest version unless one is given)")
    public Connector get(@Parameter(hidden = true) @RequestHeader(value = "X-Api-Key", required = false) String apiKey,
                         @PathVariable("id") String id, @RequestParam(value = "version", required = false) Integer version) {
        EngineApiAccess.verify(apiProperties, apiKey);
        return catalog.get(id, version);
    }

    @GetMapping("/{id}/operations/{operation}")
    @Operation(operationId = "describeConnectorOperation", summary = "An operation's inputs, outputs and errors, with an example step")
    public ConnectorCatalog.OperationDescription operation(
            @Parameter(hidden = true) @RequestHeader(value = "X-Api-Key", required = false) String apiKey,
            @PathVariable("id") String id, @PathVariable("operation") String operation,
            @RequestParam(value = "version", required = false) Integer version) {
        EngineApiAccess.verify(apiProperties, apiKey);
        return catalog.describe(id, version, operation);
    }

    @ExceptionHandler(NoSuchElementException.class)
    ProblemDetail missing(NoSuchElementException error) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, error.getMessage());
    }
}
