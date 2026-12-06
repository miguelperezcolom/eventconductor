package io.mateu.workflow.integration.connectors;

import io.mateu.workflow.mcp.McpTools;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.util.List;

/**
 * The connectors as MCP tools — read-only, so an assistant can write an HTTP_CALL step that names an operation
 * ({@code http: { operation: slack/chat.postMessage, auth: { credential: ... }, input: {...} }}).
 */
public class ConnectorMcpTools implements McpTools {

    private final ConnectorCatalog catalog;

    public ConnectorMcpTools(ConnectorCatalog catalog) {
        this.catalog = catalog;
    }

    @Tool(description = "List the connectors an HTTP_CALL step can use with http.operation: <connector>/<operation>"
            + " — id, version, title, base URL, the credential types each takes and its operations (name, title,"
            + " method, path). Latest version of each, unless allVersions is true.")
    public List<ConnectorCatalog.ConnectorSummary> listConnectors(
            @ToolParam(description = "Every version of each connector, not only the latest", required = false)
            Boolean allVersions) {
        return catalog.list(Boolean.TRUE.equals(allVersions));
    }

    @Tool(description = "Describe one connector operation: its inputs (type, required, default), outputs (what the"
            + " step can write into process variables), named errors and accepted credential types, with an example"
            + " HTTP_CALL step that uses it. The step gives input values as templates over the process; it does not"
            + " set method, url, path, query, headers or body — the operation does.")
    public ConnectorCatalog.OperationDescription describeConnectorOperation(
            @ToolParam(description = "The connector id, e.g. slack") String connector,
            @ToolParam(description = "The operation name, e.g. chat.postMessage") String operation,
            @ToolParam(description = "A connector version; the latest when omitted", required = false) Integer version) {
        return catalog.describe(connector, version, operation);
    }
}
