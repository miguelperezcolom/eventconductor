package io.mateu.workflow.integration.credentials;

import io.mateu.workflow.mcp.McpTools;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.util.List;

/**
 * OAuth2 apps as MCP tools — read-only: which apps credentials can be authorised against, their scopes and hosts.
 * Never a client id or secret; consent flows are started by a person, in the console or over REST.
 */
public class OAuth2McpTools implements McpTools {

    private final OAuth2Service service;

    public OAuth2McpTools(OAuth2Service service) {
        this.service = service;
    }

    /** What a tool returns about an app. */
    public record OAuth2AppSummary(String name, String description, String source, List<String> scopes,
                                   List<String> hosts, List<String> credentials) {
    }

    @Tool(description = "List the OAuth2 apps oauth2-authorization-code credentials are granted to (Google, Slack,"
            + " Microsoft…) — name, default scopes and API hosts. Never returns client ids or secrets. A credential is"
            + " created by a person consenting in a browser (POST /workflow/api/oauth2/authorizations), not through MCP.")
    public List<OAuth2AppSummary> listOAuth2Apps() {
        return service.listApps().stream().map(app -> summary(app, null)).toList();
    }

    @Tool(description = "One OAuth2 app (no client id or secret) and the credentials granted to it.")
    public OAuth2AppSummary getOAuth2App(@ToolParam(description = "The app's name") String name) {
        return summary(service.getApp(name), service.credentialsOf(name));
    }

    private static OAuth2AppSummary summary(OAuth2App app, List<String> credentials) {
        return new OAuth2AppSummary(app.name(), app.description(), app.source(), app.scopes(), app.hosts(), credentials);
    }
}
