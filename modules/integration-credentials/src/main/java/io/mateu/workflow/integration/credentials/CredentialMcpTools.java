package io.mateu.workflow.integration.credentials;

import io.mateu.workflow.mcp.McpTools;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.util.List;

/**
 * The credential store as MCP tools — read-only: names, types, hosts and status, so an assistant can write
 * a definition that names an existing credential. MCP never receives or sets a secret value.
 */
public class CredentialMcpTools implements McpTools {

    private final CredentialService service;

    public CredentialMcpTools(CredentialService service) {
        this.service = service;
    }

    /** What a tool returns about a credential: never a secret. */
    public record CredentialSummary(String name, String type, String description, List<String> hosts, String status,
                                    String statusReason, String lastUsedAt, List<String> usedBy) {
    }

    @Tool(description = "List the stored credentials an HTTP_CALL step can name with auth: { credential: NAME } —"
            + " name, type (basic, bearer, api-key, oauth2-client-credentials, oauth2-authorization-code), the hosts each may be sent to, and"
            + " whether it is ACTIVE, DISABLED or NEEDS_REAUTH. Never returns secret values; credentials are created"
            + " and rotated by an operator in the console or over REST, not through MCP.")
    public List<CredentialSummary> listCredentials() {
        return service.list().stream().map(credential -> summary(credential, null)).toList();
    }

    @Tool(description = "One stored credential (no secret values) and the workflow definitions that name it.")
    public CredentialSummary getCredential(@ToolParam(description = "The credential's name") String name) {
        return summary(service.get(name), service.usedBy(name));
    }

    private static CredentialSummary summary(Credential credential, List<String> usedBy) {
        return new CredentialSummary(credential.name(), credential.type().id(), credential.description(),
                credential.hosts(), credential.status().name(), credential.statusReason(),
                credential.lastUsedAt() == null ? null : credential.lastUsedAt().toString(), usedBy);
    }
}
