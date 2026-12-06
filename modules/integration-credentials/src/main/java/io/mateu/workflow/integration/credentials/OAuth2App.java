package io.mateu.workflow.integration.credentials;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * An OAuth2 client registration — the app users grant access to (a Google Cloud OAuth client, a Slack app,
 * a Microsoft Entra app registration) — shared by every {@code oauth2-authorization-code} credential granted
 * to it. Everything but its client id and secret, which are sealed like a credential's secrets and never
 * returned: safe to list, log and return over REST.
 *
 * @param authorizationUri        where the user's browser is sent to consent
 * @param tokenUri                where the engine exchanges a code, and refreshes tokens
 * @param scopes                  the scopes asked for when an authorization names none
 * @param pkce                    whether to send a PKCE challenge (S256) — on unless the provider rejects it
 * @param clientAuthentication    {@code basic} (client_secret_basic, the default) or {@code post}
 *                                (client_secret_post: id and secret in the form)
 * @param authorizationParameters extra query parameters for the consent page, e.g. Google's
 *                                {@code access_type: offline} and {@code prompt: consent} to get a refresh token
 * @param hosts                   the API hosts a credential granted to this app is bound to when its
 *                                authorization lists none
 * @param source                  {@code store} (created over REST) or {@code configuration}
 *                                ({@code workflow.credentials.oauth2.apps}, read-only)
 */
public record OAuth2App(String name, String description, String authorizationUri, String tokenUri, List<String> scopes,
                        boolean pkce, String clientAuthentication, Map<String, String> authorizationParameters,
                        List<String> hosts, String source, Instant createdAt, String createdBy, Instant updatedAt,
                        String updatedBy) {

    public static final String STORE = "store";
    public static final String CONFIGURATION = "configuration";

    public OAuth2App {
        scopes = scopes == null ? List.of() : List.copyOf(scopes);
        hosts = hosts == null ? List.of() : List.copyOf(hosts);
        authorizationParameters = authorizationParameters == null ? Map.of() : Map.copyOf(authorizationParameters);
        clientAuthentication = clientAuthentication == null ? "basic" : clientAuthentication;
        source = source == null ? STORE : source;
    }
}
