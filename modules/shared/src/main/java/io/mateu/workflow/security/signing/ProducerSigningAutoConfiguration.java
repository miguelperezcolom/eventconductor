package io.mateu.workflow.security.signing;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * This application's signing keys ({@code workflow.security.signing.*}) and, when signing is on, the producer
 * signer every command it sends the engine goes out with. The engine uses the same keys for what it signs itself
 * and publishes them at {@code /workflow/.well-known/jwks.json}.
 */
@AutoConfiguration
@EnableConfigurationProperties(ProducerSigningAutoConfiguration.SigningProperties.class)
public class ProducerSigningAutoConfiguration {

    @ConfigurationProperties("workflow.security.signing")
    public static class SigningProperties {
        /** Sign every message sent to the engine's command topics. */
        private boolean enabled;
        /** Who this application is to the engine: the producer name it registered (iss). */
        private String issuer;
        /** The audience the envelopes are for: the engine's workflow.security.inbound.audience. */
        private String audience = "eventconductor";
        /** How long an envelope is valid: the longest a message may wait in the topic. */
        private Duration ttl = Duration.ofMinutes(10);
        /**
         * Assert a creation request's caller as the end user: only for an application that authenticated that
         * caller itself and that the engine registers with trusted-to-assert-users. The engine always does.
         */
        private boolean assertUsers;
        /** kid -> PKCS#8 PEM, in order: the first signs, all are published. None: a generated key (dev only). */
        private Map<String, String> keys = new LinkedHashMap<>();

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public String getIssuer() { return issuer; }
        public void setIssuer(String issuer) { this.issuer = issuer; }
        public String getAudience() { return audience; }
        public void setAudience(String audience) { this.audience = audience; }
        public Duration getTtl() { return ttl; }
        public void setTtl(Duration ttl) { this.ttl = ttl; }
        public Map<String, String> getKeys() { return keys; }
        public boolean isAssertUsers() { return assertUsers; }
        public void setAssertUsers(boolean assertUsers) { this.assertUsers = assertUsers; }

        /** The issuer this application signs as: the configured one, or its application name. */
        public String issuerOr(String appName) {
            return issuer == null || issuer.isBlank() ? appName : issuer;
        }
        public void setKeys(Map<String, String> keys) { this.keys = keys; }
    }

    /** The engine identified every caller it puts on a creation request itself: it always asserts them. */
    static final boolean ENGINE_PRESENT = org.springframework.util.ClassUtils.isPresent(
            "io.mateu.workflow.infra.security.InboundAuthenticity", ProducerSigningAutoConfiguration.class.getClassLoader());

    @Bean
    @ConditionalOnMissingBean
    public SigningKeys workflowSigningKeys(SigningProperties properties) {
        return SigningKeys.configuredOrGenerated(properties.getKeys());
    }

    @Bean
    public ProducerSigningInstaller producerSigningInstaller(SigningProperties properties, SigningKeys keys,
                                                             @Value("${spring.application.name:eventconductor}") String appName) {
        return new ProducerSigningInstaller(properties.isEnabled()
                ? new ProducerSigning(keys, properties.issuerOr(appName), properties.getAudience(), properties.getTtl(),
                        properties.isAssertUsers() || ENGINE_PRESENT)
                : null);
    }

    /** Installs the signer for the static send helpers, and takes it away again when the context closes. */
    public static final class ProducerSigningInstaller implements org.springframework.beans.factory.DisposableBean {
        private final ProducerSigning signing;

        ProducerSigningInstaller(ProducerSigning signing) {
            this.signing = signing;
            ProducerSigning.install(signing);
        }

        public ProducerSigning signing() {
            return signing;
        }

        @Override
        public void destroy() {
            if (ProducerSigning.current() == signing) ProducerSigning.install(null);
        }
    }
}
