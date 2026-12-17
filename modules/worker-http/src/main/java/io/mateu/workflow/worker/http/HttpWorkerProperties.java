package io.mateu.workflow.worker.http;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Configuration of the built-in {@code http-call} task: named connections, named auth profiles, the
 * secrets they (and inline auth blocks) reference, and the allowlist for absolute URLs.
 *
 * <pre>
 *   workflow:
 *     http:
 *       connections:
 *         payments: { base-url: https://payments.internal, auth: payments-oauth, read-timeout: PT10S }
 *       auth:
 *         payments-oauth: { type: oauth2-client-credentials, token-uri: https://idp/token,
 *                           client-id: ec, client-secret: "${PAYMENTS_SECRET}" }
 *         partner-key:    { type: api-key, header: X-Api-Key, value: "${PARTNER_API_KEY}",
 *                           hosts: [ api.partner.com ] }   # where an absolute url may receive it
 *       secrets:
 *         PARTNER_TOKEN: "${PARTNER_TOKEN_FROM_ENV}"      # what ${secret:PARTNER_TOKEN} in a definition resolves to
 *       allowed-hosts: [ "*.partner.com" ]
 * </pre>
 */
@ConfigurationProperties(prefix = "workflow.http")
@Getter
@Setter
public class HttpWorkerProperties {

    /** The Kafka topic the task is served on (a step's {@code topic} overrides it on the engine side). */
    private String topic = "http-calls";

    private Map<String, Connection> connections = new LinkedHashMap<>();

    private Map<String, AuthProfile> auth = new LinkedHashMap<>();

    /** Values for {@code ${secret:NAME}} references (fed from env vars, K8s secrets, Vault…). */
    private Map<String, String> secrets = new LinkedHashMap<>();

    /**
     * Whether a {@code ${secret:NAME}} that is not in {@code secrets} falls back to the environment
     * variable / Spring property {@code NAME}. False — the default since 2.27.0 — resolves only from
     * {@code secrets}, so a definition can reach no value the operator did not list; true restores the
     * earlier lookup, in which a definition author could send any value of the process's environment
     * (database passwords, cloud credentials) to a host of their choosing.
     */
    private boolean secretsFromEnvironment = false;

    /**
     * Hosts an absolute URL may target: exact names or {@code *.suffix} patterns. Empty — the default —
     * allows any public host. Internal addresses (loopback, private, link-local, the cloud metadata
     * endpoint) are refused for absolute URLs regardless; reach internal services through a connection.
     */
    private List<String> allowedHosts = new ArrayList<>();

    /**
     * Whether credentials (a named auth profile, or an inline auth block's {@code ${secret:…}} values)
     * may be sent to an absolute URL on any public host. False — the default since 2.28.0 — sends a
     * named profile only to the hosts in its {@code hosts} list (or {@code allowed-hosts}, when set) or
     * through a connection, and an inline block's secrets to an absolute URL only when
     * {@code allowed-hosts} is set: otherwise a definition author could send the operator's credentials
     * to a host of their choosing. True restores the earlier behaviour.
     */
    private boolean credentialsToAnyHost = false;

    /** Largest response body read, in bytes; a larger one fails the step. */
    private long maxResponseBytes = 1_048_576;

    /**
     * Where {@code auth: { credential: NAME }} is resolved when no credential store runs in this process
     * (a standalone HTTP worker): the engine's internal endpoint.
     */
    private Credentials credentials = new Credentials();

    @Getter
    @Setter
    public static class Credentials {
        /** The engine's base URL, e.g. {@code http://orchestrator:8080}; empty = no remote credentials. */
        private String engineUrl;
        /** Sent as {@code X-Service-Key}; must match the engine's {@code workflow.credentials.service-key}. */
        private String serviceKey;
        /** Longest a fetched credential is kept before asking again (a token's expiry shortens it). */
        private Duration cacheTtl = Duration.ofMinutes(5);
    }

    /** Timeouts for absolute URLs (a connection has its own). */
    private Duration connectTimeout = Duration.ofSeconds(5);
    private Duration readTimeout = Duration.ofSeconds(30);

    @Getter
    @Setter
    public static class Connection {
        private String baseUrl;
        /** Default auth profile for calls on this connection; a step may name another. */
        private String auth;
        private Duration connectTimeout = Duration.ofSeconds(5);
        private Duration readTimeout = Duration.ofSeconds(30);
        private Map<String, String> headers = new LinkedHashMap<>();
        /** Header carrying the step execution id so a retry is not applied twice; {@code none} to omit it. */
        private String idempotencyHeader = "Idempotency-Key";
    }

    @Getter
    @Setter
    public static class AuthProfile {
        /**
         * {@code none}, {@code basic}, {@code bearer}, {@code api-key}, {@code oauth2-client-credentials} or
         * {@code on-behalf-of} (a token for {@code audience} and {@code scope} on behalf of the process's user, from
         * the worker's token exchange: {@code TaskContext.tokenFor}).
         */
        private String type = "none";
        /** on-behalf-of: the audience to get the user's token for. */
        private String audience;
        private String username;
        private String password;
        private String token;
        /** api-key: the header name (or the query parameter name, with {@code in: query}). */
        private String header = "X-Api-Key";
        private String value;
        /** api-key: {@code header} (default) or {@code query}. */
        private String in = "header";
        private String tokenUri;
        private String clientId;
        private String clientSecret;
        private String scope;
        /**
         * Hosts this profile's credentials may be sent to: exact names or {@code *.suffix} patterns. A
         * profile is applied to an absolute URL only when its host matches this list — or, when the list
         * is empty, {@code workflow.http.allowed-hosts} is set (the host already passed it). When set, it
         * also restricts the connections the profile is used on. Empty and used through a connection: the
         * profile is bound to that connection's base URL.
         */
        private List<String> hosts = new ArrayList<>();
    }
}
