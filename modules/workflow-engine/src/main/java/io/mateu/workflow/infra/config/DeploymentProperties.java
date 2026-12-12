package io.mateu.workflow.infra.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The definitions deployment API ({@code PUT/DELETE /workflow/api/definitions/{id}}): publishing a
 * workflow over HTTP — from the IDE plugins' "Deploy to engine", or a CI job — instead of from a
 * directory or a git repository.
 *
 * <p>Off by default, and never anonymous. Who may deploy is decided by one of three mechanisms, all of
 * which the server configures:
 * <ul>
 *   <li><b>API key</b>: {@link #apiKeys} — a named key sent as {@code X-Api-Key}; the name is who
 *       deployed, in the audit log.</li>
 *   <li><b>HTTP Basic</b> or <b>OAuth2 bearer token</b>: the application's own Spring Security
 *       (the standalone app's users, or a JWT resource server) authenticates the caller, who must then
 *       hold every role in {@link #requiredRoles} and every scope in {@link #requiredScopes}.</li>
 * </ul>
 */
@ConfigurationProperties(prefix = "workflow.deployment")
@Getter
@Setter
public class DeploymentProperties {

    /** Whether the deployment API answers at all. Off: every call is 404. */
    private boolean enabled;

    /**
     * Roles an authenticated caller (HTTP Basic, OAuth2) must hold, all of them, to deploy or archive —
     * e.g. {@code eventconductor-deployer}. With neither roles nor scopes configured, only the API keys
     * can deploy: an identified caller is refused (403) rather than let in by an empty requirement.
     */
    private List<String> requiredRoles = new ArrayList<>();

    /** Scopes an OAuth2 caller must hold, all of them — e.g. {@code eventconductor.deploy}. */
    private List<String> requiredScopes = new ArrayList<>();

    /**
     * Deployment API keys by name: {@code workflow.deployment.api-keys.ci=<key>}. The value is the key
     * itself or, better, its SHA-256 as {@code {sha256}<hex>}, so the configuration holds no usable
     * secret. Compared in constant time. A key here can only deploy and archive definitions: it is not
     * the engine API key ({@code workflow.message-api.api-key}) and does not open the rest of the API.
     */
    private Map<String, String> apiKeys = new LinkedHashMap<>();

    /**
     * Let a caller with no identity at all deploy. Only for a local engine bound to 127.0.0.1 — the IDE
     * plugins' engine started on the fly — never one reachable on a network. Off by default.
     */
    private boolean allowUnidentified;
}
