package io.mateu.workflow.worker.api;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Worker runtime settings.
 *
 * <pre>
 *   eventconductor:
 *     worker:
 *       strict: false   # a task with no handler is warned about; true = fail it (ERROR)
 * </pre>
 */
@ConfigurationProperties(prefix = "eventconductor.worker")
public class WorkerProperties {

    /**
     * What to do with a dispatched task no registered handler serves. {@code false} (default) logs
     * a warning and ignores it; {@code true} replies {@code ERROR} so the gap is loud.
     */
    private boolean strict = false;

    public boolean isStrict() {
        return strict;
    }

    public void setStrict(boolean strict) {
        this.strict = strict;
    }

    /** {@code eventconductor.worker.encryption.*}: how this worker treats sealed (sensitive) variables. */
    private final Encryption encryption = new Encryption();

    public Encryption getEncryption() {
        return encryption;
    }

    /**
     * With keys configured ({@code workflow.encryption.keys.<id>}), the worker opens sealed inputs and seals
     * the outputs named like them; {@code enabled=false} hands them to handlers sealed instead.
     * {@code sensitive-variables} adds output names (or globs) to seal even when no input of that name came
     * sealed.
     */
    public static class Encryption {

        private boolean enabled = true;
        private java.util.List<String> sensitiveVariables = new java.util.ArrayList<>();

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public java.util.List<String> getSensitiveVariables() {
            return sensitiveVariables;
        }

        public void setSensitiveVariables(java.util.List<String> sensitiveVariables) {
            this.sensitiveVariables = sensitiveVariables == null ? new java.util.ArrayList<>() : sensitiveVariables;
        }
    }

    /** {@code eventconductor.worker.task-assertions.*}: how this worker checks a task is one the engine sent. */
    private final TaskAssertions taskAssertions = new TaskAssertions();

    public TaskAssertions getTaskAssertions() {
        return taskAssertions;
    }

    /**
     * {@code mode}: {@code off} (default), {@code warn} or {@code enforce}. {@code jwks-uri}: the engine's keys
     * ({@code <engine>/workflow/.well-known/jwks.json}; a remote worker defaults to its engine's). {@code issuer}:
     * the engine's name the assertion must carry (any, when unset). {@code audiences}: the topics this worker
     * serves (any, when unset).
     */
    public static class TaskAssertions {
        private io.mateu.workflow.security.signing.TaskAssertionVerifier.Mode mode =
                io.mateu.workflow.security.signing.TaskAssertionVerifier.Mode.OFF;
        private String jwksUri;
        private String issuer;
        private java.util.List<String> audiences = new java.util.ArrayList<>();
        private java.time.Duration clockSkew = java.time.Duration.ofSeconds(30);

        public io.mateu.workflow.security.signing.TaskAssertionVerifier.Mode getMode() { return mode; }
        public void setMode(io.mateu.workflow.security.signing.TaskAssertionVerifier.Mode mode) { this.mode = mode; }
        public String getJwksUri() { return jwksUri; }
        public void setJwksUri(String jwksUri) { this.jwksUri = jwksUri; }
        public String getIssuer() { return issuer; }
        public void setIssuer(String issuer) { this.issuer = issuer; }
        public java.util.List<String> getAudiences() { return audiences; }
        public void setAudiences(java.util.List<String> audiences) { this.audiences = audiences; }
        public java.time.Duration getClockSkew() { return clockSkew; }
        public void setClockSkew(java.time.Duration clockSkew) { this.clockSkew = clockSkew; }
    }

    /**
     * The verifier these properties describe; null when the mode is off.
     *
     * @param defaultJwksUri the engine's JWKS when {@code jwks-uri} is not set (a remote worker knows its engine)
     * @param localKeys      the engine's keys when it runs in this JVM (embedded); null otherwise
     */
    public io.mateu.workflow.security.signing.TaskAssertionVerifier taskAssertionVerifier(String defaultJwksUri,
            java.util.function.Supplier<com.nimbusds.jose.jwk.JWKSet> localKeys) {
        if (taskAssertions.getMode() == null
                || taskAssertions.getMode() == io.mateu.workflow.security.signing.TaskAssertionVerifier.Mode.OFF) {
            return null;
        }
        var uri = taskAssertions.getJwksUri() != null && !taskAssertions.getJwksUri().isBlank()
                ? taskAssertions.getJwksUri() : defaultJwksUri;
        java.util.function.Supplier<com.nimbusds.jose.jwk.JWKSet> keys = uri != null && !uri.isBlank()
                ? new io.mateu.workflow.security.signing.RemoteJwks(uri, java.time.Duration.ofMinutes(10)) : localKeys;
        if (keys == null) {
            throw new IllegalStateException("eventconductor.worker.task-assertions.mode=" + taskAssertions.getMode()
                    + " needs the engine's keys: set eventconductor.worker.task-assertions.jwks-uri"
                    + " (<engine>/workflow/.well-known/jwks.json)");
        }
        return new io.mateu.workflow.security.signing.TaskAssertionVerifier(taskAssertions.getMode(), keys,
                taskAssertions.getIssuer(), taskAssertions.getAudiences(), taskAssertions.getClockSkew(), null);
    }

    /** {@code eventconductor.worker.token-exchange.*}: how {@link TaskContext#tokenFor} gets tokens. */
    private final TokenExchange tokenExchange = new TokenExchange();

    public TokenExchange getTokenExchange() {
        return tokenExchange;
    }

    /**
     * {@code mode}: {@code none} (default), {@code direct} (this worker exchanges the engine's initiator token at
     * {@code token-uri} with {@code client-id}/{@code client-secret}) or {@code engine} (the engine exchanges, asked at
     * {@code engine-url} with {@code api-key}; a remote worker defaults both to its own).
     */
    public static class TokenExchange {
        private String mode = "none";
        private String tokenUri;
        private String clientId;
        private String clientSecret;
        private String engineUrl;
        private String apiKey;

        public String getMode() { return mode; }
        public void setMode(String mode) { this.mode = mode; }
        public String getTokenUri() { return tokenUri; }
        public void setTokenUri(String tokenUri) { this.tokenUri = tokenUri; }
        public String getClientId() { return clientId; }
        public void setClientId(String clientId) { this.clientId = clientId; }
        public String getClientSecret() { return clientSecret; }
        public void setClientSecret(String clientSecret) { this.clientSecret = clientSecret; }
        public String getEngineUrl() { return engineUrl; }
        public void setEngineUrl(String engineUrl) { this.engineUrl = engineUrl; }
        public String getApiKey() { return apiKey; }
        public void setApiKey(String apiKey) { this.apiKey = apiKey; }
    }

    /**
     * The token source these properties describe; null for {@code none}.
     *
     * @param defaultEngineUrl the engine this worker talks to, when it knows it (a remote worker)
     * @param defaultApiKey    the key it talks to the engine with
     */
    public TaskTokens taskTokens(String defaultEngineUrl, String defaultApiKey) {
        var mode = tokenExchange.getMode() == null ? "none" : tokenExchange.getMode().trim().toLowerCase(java.util.Locale.ROOT);
        return switch (mode) {
            case "none", "" -> null;
            case "direct" -> {
                if (tokenExchange.getTokenUri() == null || tokenExchange.getTokenUri().isBlank()) {
                    throw new IllegalStateException("eventconductor.worker.token-exchange.mode=direct needs token-uri,"
                            + " client-id and client-secret (the identity provider's token endpoint and this worker's client)");
                }
                yield new DirectTaskTokens(new io.mateu.workflow.security.signing.TokenExchanger(
                        tokenExchange.getTokenUri(), tokenExchange.getClientId(), tokenExchange.getClientSecret()));
            }
            case "engine" -> {
                var url = tokenExchange.getEngineUrl() != null && !tokenExchange.getEngineUrl().isBlank()
                        ? tokenExchange.getEngineUrl() : defaultEngineUrl;
                if (url == null || url.isBlank()) {
                    throw new IllegalStateException("eventconductor.worker.token-exchange.mode=engine needs engine-url");
                }
                yield new EngineTaskTokens(url, tokenExchange.getApiKey() != null ? tokenExchange.getApiKey() : defaultApiKey);
            }
            default -> throw new IllegalStateException("eventconductor.worker.token-exchange.mode must be none, direct or"
                    + " engine, not '" + tokenExchange.getMode() + "'");
        };
    }

    /** The worker-side encryption these properties describe, over the application's keys. */
    public WorkerVariableEncryption workerEncryption(io.mateu.workflow.crypto.VariableEncryption keys) {
        if (!encryption.isEnabled() || keys == null || !keys.enabled()) {
            return WorkerVariableEncryption.NONE;
        }
        return new WorkerVariableEncryption(keys, encryption.getSensitiveVariables());
    }
}
