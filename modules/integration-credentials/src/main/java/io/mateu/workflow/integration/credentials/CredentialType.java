package io.mateu.workflow.integration.credentials;

import java.util.Arrays;
import java.util.List;
import java.util.Set;

/**
 * What a credential is, and which of its fields are <em>settings</em> (shown, not secret — an API key's
 * header name, a token endpoint) and which are <em>secrets</em> (encrypted, never shown again once saved).
 */
public enum CredentialType {

    BASIC("basic", List.of(), List.of("username", "password"), List.of("username", "password")),
    BEARER("bearer", List.of(), List.of("token"), List.of("token")),
    API_KEY("api-key", List.of("header", "in"), List.of("value"), List.of("value")),
    OAUTH2_CLIENT_CREDENTIALS("oauth2-client-credentials", List.of("tokenUri", "scope"),
            List.of("clientId", "clientSecret"), List.of("clientId", "clientSecret")),
    /**
     * A user's consent to an {@link OAuth2App}, granted through the authorization-code flow
     * ({@code POST /workflow/api/oauth2/authorizations}) — or imported with an existing refresh token. The
     * engine refreshes its access token; a worker only ever receives that access token, as {@code bearer}.
     */
    OAUTH2_AUTHORIZATION_CODE("oauth2-authorization-code", List.of("app", "scope"),
            List.of("refreshToken", "accessToken"), List.of());

    private final String id;
    private final List<String> settings;
    private final List<String> secrets;
    private final List<String> requiredSecrets;

    CredentialType(String id, List<String> settings, List<String> secrets, List<String> requiredSecrets) {
        this.id = id;
        this.settings = settings;
        this.secrets = secrets;
        this.requiredSecrets = requiredSecrets;
    }

    /**
     * As written in an API call: {@code basic}, {@code bearer}, {@code api-key}, {@code oauth2-client-credentials},
     * {@code oauth2-authorization-code}.
     */
    public String id() {
        return id;
    }

    public List<String> settings() {
        return settings;
    }

    public List<String> secrets() {
        return secrets;
    }

    public List<String> requiredSecrets() {
        return requiredSecrets;
    }

    public static CredentialType of(String id) {
        return Arrays.stream(values()).filter(type -> type.id.equals(id)).findFirst()
                .orElseThrow(() -> new CredentialException.Invalid("unknown credential type '" + id + "' (one of "
                        + String.join(", ", Arrays.stream(values()).map(CredentialType::id).toList()) + ")"));
    }

    /** The field names this type knows. */
    public Set<String> fields() {
        var all = new java.util.LinkedHashSet<>(settings);
        all.addAll(secrets);
        return all;
    }
}
