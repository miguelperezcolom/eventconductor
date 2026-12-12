package io.mateu.workflow.integration.specs;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code workflow.openapi-triggers.*}: the HTTP endpoints the engine serves for the definitions' OpenAPI triggers.
 * Off unless {@code enabled}; never anonymous unless the operation says so ({@code security: []} or none) and
 * {@code allow-anonymous} agrees.
 */
@ConfigurationProperties(prefix = "workflow.openapi-triggers")
@Getter
@Setter
public class OpenApiTriggerProperties {

    /** Serve the endpoints at all ({@code /workflow/api/openapi/<workflow>/<the operation's path>}). */
    private boolean enabled;

    /**
     * Keys accepted for an operation's {@code apiKey} security scheme, by name (the name is what the audit log
     * says): the key itself, or {@code {sha256}<hex>} of it.
     */
    private Map<String, String> apiKeys = new LinkedHashMap<>();

    /**
     * Roles a caller the application authenticated (HTTP Basic, an OAuth2 bearer token) must hold for an operation
     * secured by an {@code http} or {@code oauth2}/{@code openIdConnect} scheme, besides the scopes the operation's
     * security requirement lists.
     */
    private List<String> requiredRoles = new ArrayList<>();

    /** Serve operations that declare no security, or {@code security: []}, without credentials. */
    private boolean allowAnonymous;

    /** The largest request body accepted, in bytes. */
    private int maxBodyBytes = 1_048_576;
}
