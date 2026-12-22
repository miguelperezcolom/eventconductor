package io.mateu.workflow.integration.credentials;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * <pre>
 *   workflow:
 *     credentials:
 *       master-key: ${CREDENTIALS_MASTER_KEY}   # 32 random bytes, base64 (openssl rand -base64 32)
 *       service-key: ${CREDENTIALS_SERVICE_KEY} # what standalone HTTP workers send as X-Service-Key
 *       persistence: auto                        # auto (jdbc with a data source, else mongo with a MongoDB) | jdbc | mongo | memory
 * </pre>
 * Without a master key the store is disabled: it lists nothing new, creates nothing, resolves nothing —
 * credentials are never kept in clear.
 */
@ConfigurationProperties(prefix = "workflow.credentials")
@Getter
@Setter
public class CredentialsProperties {

    /** Whether the store's beans are created at all. */
    private boolean enabled = true;

    /** The master key (base64, 32 bytes) data keys are wrapped with — key id {@code master}. */
    private String masterKey;

    /** Several master keys for rotation: id → base64; {@link #activeKey} names the one that wraps. */
    private Map<String, String> keys = new LinkedHashMap<>();

    private String activeKey;

    /**
     * What a standalone HTTP worker must send as {@code X-Service-Key} to the internal endpoint
     * ({@code /workflow/internal/credentials/{name}/access}). Empty: the endpoint answers 404.
     */
    private String serviceKey;

    /** {@code auto}, {@code jdbc} or {@code memory}. */
    private String persistence = "auto";

    /** OAuth2 authorization code: the consent flow and the apps defined in configuration. */
    private OAuth2 oauth2 = new OAuth2();

    /**
     * <pre>
     *   workflow.credentials.oauth2:
     *     redirect-uri: https://engine.acme.com/workflow/oauth2/callback   # registered with every app
     *     completion-url: https://console.acme.com/credentials             # optional: where the browser goes after
     *     authorization-ttl: 10m
     *     apps:
     *       google:
     *         authorization-uri: https://accounts.google.com/o/oauth2/v2/auth
     *         token-uri: https://oauth2.googleapis.com/token
     *         client-id: ${GOOGLE_CLIENT_ID}
     *         client-secret: ${GOOGLE_CLIENT_SECRET}
     *         scopes: [https://www.googleapis.com/auth/spreadsheets]
     *         authorization-parameters: { access_type: offline, prompt: consent }
     *         hosts: [sheets.googleapis.com]
     * </pre>
     */
    @Getter
    @Setter
    public static class OAuth2 {

        /**
         * The callback URL as the provider must redirect to it — the engine's public URL followed by
         * {@code /workflow/oauth2/callback}, registered with every app. Empty: derived from the request that
         * starts the flow (fine on a laptop; set it behind a proxy or an ingress).
         */
        private String redirectUri;

        /**
         * Where the callback sends the browser once it is done, with {@code ?credential=…&result=authorized} or
         * {@code &result=failed&error=…}. Empty: the callback answers a small page saying how it went.
         */
        private String completionUrl;

        /** How long a started consent flow can be completed (its {@code state} is single-use). */
        private java.time.Duration authorizationTtl = java.time.Duration.ofMinutes(10);

        /** Apps defined in configuration (read-only over the API); name → app. */
        private Map<String, App> apps = new LinkedHashMap<>();
    }

    @Getter
    @Setter
    public static class App {
        private String description;
        private String authorizationUri;
        private String tokenUri;
        private String clientId;
        private String clientSecret;
        private java.util.List<String> scopes = new java.util.ArrayList<>();
        private boolean pkce = true;
        /** {@code basic} or {@code post}. */
        private String clientAuthentication = "basic";
        private Map<String, String> authorizationParameters = new LinkedHashMap<>();
        private java.util.List<String> hosts = new java.util.ArrayList<>();
    }
}
