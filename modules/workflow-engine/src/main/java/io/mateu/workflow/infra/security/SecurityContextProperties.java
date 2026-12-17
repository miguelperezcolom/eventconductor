package io.mateu.workflow.infra.security;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Inbound authenticity and engine-verified tokens (design/security-context.md, phase 2). */
public final class SecurityContextProperties {

    private SecurityContextProperties() {
    }

    /** {@code workflow.security.jwt.*}: the engine verifies bearer JWTs itself. */
    @ConfigurationProperties("workflow.security.jwt")
    public static class Jwt {
        /** The issuer: its {@code /.well-known/openid-configuration} names the keys, and every token must carry it. */
        private String issuerUri;
        /** The issuer's keys directly (instead of discovering them from issuer-uri). */
        private String jwkSetUri;
        /** Accepted audiences; empty accepts any. */
        private List<String> audiences = new ArrayList<>();
        private Duration clockSkew = Duration.ofSeconds(60);

        public boolean configured() {
            return (issuerUri != null && !issuerUri.isBlank()) || (jwkSetUri != null && !jwkSetUri.isBlank());
        }

        public String getIssuerUri() { return issuerUri; }
        public void setIssuerUri(String issuerUri) { this.issuerUri = issuerUri; }
        public String getJwkSetUri() { return jwkSetUri; }
        public void setJwkSetUri(String jwkSetUri) { this.jwkSetUri = jwkSetUri; }
        public List<String> getAudiences() { return audiences; }
        public void setAudiences(List<String> audiences) { this.audiences = audiences; }
        public Duration getClockSkew() { return clockSkew; }
        public void setClockSkew(Duration clockSkew) { this.clockSkew = clockSkew; }
    }

    /** {@code workflow.security.inbound.*}: signed messages on the command topics. */
    @ConfigurationProperties("workflow.security.inbound")
    public static class Inbound {
        /** What envelopes must be addressed to (their aud). */
        private String audience = "eventconductor";
        /** off, warn or enforce, for every command topic without a mode of its own. */
        private Mode mode = Mode.OFF;
        /** Per topic (upstream, upstream-<shard>, messages): its mode. */
        private Map<String, Topic> topics = new LinkedHashMap<>();
        /** The producers whose envelopes are accepted, by name (their iss). The engine itself is always one. */
        private Map<String, Producer> producers = new LinkedHashMap<>();
        /** How long past its expiry an end user's token carried in a message is still accepted (queue delay). */
        private Duration userTokenGrace = Duration.ofMinutes(15);
        private Duration clockSkew = Duration.ofSeconds(30);

        public Mode modeOf(String topic) {
            var own = topics.get(topic);
            return own != null && own.getMode() != null ? own.getMode() : mode;
        }

        public String getAudience() { return audience; }
        public void setAudience(String audience) { this.audience = audience; }
        public Mode getMode() { return mode; }
        public void setMode(Mode mode) { this.mode = mode; }
        public Map<String, Topic> getTopics() { return topics; }
        public void setTopics(Map<String, Topic> topics) { this.topics = topics; }
        public Map<String, Producer> getProducers() { return producers; }
        public void setProducers(Map<String, Producer> producers) { this.producers = producers; }
        public Duration getUserTokenGrace() { return userTokenGrace; }
        public void setUserTokenGrace(Duration userTokenGrace) { this.userTokenGrace = userTokenGrace; }
        public Duration getClockSkew() { return clockSkew; }
        public void setClockSkew(Duration clockSkew) { this.clockSkew = clockSkew; }
    }

    /** {@code workflow.security.initiator-tokens.*}: send a user initiator's signed statement with every task. */
    @ConfigurationProperties("workflow.security.initiator-tokens")
    public static class InitiatorTokens {
        /** Send it (off by default): workers that exchange tokens directly need it. */
        private boolean enabled;
        /** Its aud: the identity provider that exchanges it (Keycloak: the realm's issuer URL). */
        private String audience;
        private Duration ttl = Duration.ofMinutes(15);

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public String getAudience() { return audience; }
        public void setAudience(String audience) { this.audience = audience; }
        public Duration getTtl() { return ttl; }
        public void setTtl(Duration ttl) { this.ttl = ttl; }
    }

    /** {@code workflow.security.token-exchange.*}: the engine's own token exchange, for engine-mediated workers. */
    @ConfigurationProperties("workflow.security.token-exchange")
    public static class TokenExchange {
        private String tokenUri;
        private String clientId;
        private String clientSecret;
        /** The audiences the engine may obtain tokens for; none until listed. */
        private List<String> allowedAudiences = new ArrayList<>();

        public String getTokenUri() { return tokenUri; }
        public void setTokenUri(String tokenUri) { this.tokenUri = tokenUri; }
        public String getClientId() { return clientId; }
        public void setClientId(String clientId) { this.clientId = clientId; }
        public String getClientSecret() { return clientSecret; }
        public void setClientSecret(String clientSecret) { this.clientSecret = clientSecret; }
        public List<String> getAllowedAudiences() { return allowedAudiences; }
        public void setAllowedAudiences(List<String> allowedAudiences) { this.allowedAudiences = allowedAudiences; }
    }

    public enum Mode { OFF, WARN, ENFORCE }

    public static class Topic {
        private Mode mode;
        public Mode getMode() { return mode; }
        public void setMode(Mode mode) { this.mode = mode; }
    }

    public static class Producer {
        /** Where the producer publishes its public keys. */
        private String jwksUri;
        /** Or its public keys directly: kid -> PEM (SubjectPublicKeyInfo). */
        private Map<String, String> publicKeys = new LinkedHashMap<>();
        /** Whether its envelopes may assert the end user (ec_user) rather than only themselves. */
        private boolean trustedToAssertUsers;

        public String getJwksUri() { return jwksUri; }
        public void setJwksUri(String jwksUri) { this.jwksUri = jwksUri; }
        public Map<String, String> getPublicKeys() { return publicKeys; }
        public void setPublicKeys(Map<String, String> publicKeys) { this.publicKeys = publicKeys; }
        public boolean isTrustedToAssertUsers() { return trustedToAssertUsers; }
        public void setTrustedToAssertUsers(boolean trustedToAssertUsers) { this.trustedToAssertUsers = trustedToAssertUsers; }
    }
}
