package io.mateu.workflow.worker.http;

import io.mateu.workflow.worker.api.TaskRegistration;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

import java.net.InetAddress;
import java.util.Map;

/**
 * Registers the built-in {@code http-call@1} and {@code http-poll@1} tasks wherever this module is on the classpath: the
 * transport (worker-embedded in the engine's pod, worker-kafka in a worker deployment) collects it
 * like any task. {@code workflow.http.enabled=false} leaves it out.
 */
@AutoConfiguration
@ConditionalOnProperty(name = "workflow.http.enabled", havingValue = "true", matchIfMissing = true)
@EnableConfigurationProperties(HttpWorkerProperties.class)
public class HttpWorkerAutoConfiguration {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(HttpWorkerAutoConfiguration.class);

    @Bean
    @ConditionalOnMissingBean
    public HttpCallHandler httpCallHandler(HttpWorkerProperties properties, Environment environment,
                                           ObjectProvider<io.micrometer.core.instrument.MeterRegistry> registry,
                                           ObjectProvider<io.mateu.workflow.worker.api.credentials.CredentialResolver> credentialResolvers) {
        var secrets = new SecretResolver(secretLookup(properties, environment), properties.isSecretsFromEnvironment());
        var guard = new HostGuard(properties.getAllowedHosts(), InetAddress::getAllByName);
        var connectionOnly = connectionOnlyProfiles(properties);
        if (!connectionOnly.isEmpty()) {
            log.info("HTTP_CALL auth profile(s) {} have no 'hosts' and workflow.http.allowed-hosts is empty: they are"
                    + " applied only through a connection; a step using one on an absolute url fails with"
                    + " HTTP_FORBIDDEN_AUTH. List where each may go in workflow.http.auth.<name>.hosts.", connectionOnly);
        }
        // A credential store in this process (integration-credentials) wins; otherwise the engine's endpoint,
        // when one is configured. Looked up per call: the store may register after this handler.
        var engineUrl = properties.getCredentials().getEngineUrl();
        var remote = engineUrl == null || engineUrl.isBlank() ? null : new RemoteCredentialResolver(engineUrl,
                properties.getCredentials().getServiceKey(), properties.getCredentials().getCacheTtl());
        java.util.function.Supplier<io.mateu.workflow.worker.api.credentials.CredentialResolver> credentials = () -> {
            var local = credentialResolvers.getIfAvailable();
            return local != null ? local : remote;
        };
        return new HttpCallHandler(properties, secrets, guard, metricsFor(registry), credentials);
    }

    /** The named profiles that, as configured, can only be used through a connection. */
    static java.util.List<String> connectionOnlyProfiles(HttpWorkerProperties properties) {
        if (properties.isCredentialsToAnyHost() || !properties.getAllowedHosts().isEmpty()) {
            return java.util.List.of();
        }
        return properties.getAuth().entrySet().stream()
                .filter(entry -> entry.getValue().getHosts() == null || entry.getValue().getHosts().isEmpty())
                .map(Map.Entry::getKey)
                .sorted()
                .toList();
    }

    /**
     * {@code workflow.http.secrets} first; then — unless {@code workflow.http.secrets-from-environment}
     * is false — any environment variable or Spring property of that name.
     */
    static java.util.function.Function<String, String> secretLookup(HttpWorkerProperties properties,
                                                                    Environment environment) {
        if (properties.isSecretsFromEnvironment() && properties.getAllowedHosts().isEmpty()) {
            log.warn("workflow.http.secrets-from-environment is true and workflow.http.allowed-hosts is empty: "
                    + "a workflow definition author can reference ${secret:NAME} for ANY environment variable or "
                    + "Spring property of this process (database passwords, cloud credentials...) and send it to "
                    + "any public host. Set workflow.http.secrets-from-environment=false and list the secrets "
                    + "definitions may use under workflow.http.secrets, and/or restrict workflow.http.allowed-hosts.");
        }
        return name -> {
            var configured = properties.getSecrets().get(name);
            if (configured != null || !properties.isSecretsFromEnvironment()) {
                return configured;
            }
            return environment.getProperty(name);
        };
    }

    @Bean
    @SuppressWarnings({"rawtypes", "unchecked"})
    public TaskRegistration httpCallTaskRegistration(HttpCallHandler handler, HttpWorkerProperties properties) {
        return new TaskRegistration<>("http-call", 1, properties.getTopic(), HttpCallHandler.Input.class,
                (Class<Map<String, Object>>) (Class) Map.class, handler);
    }

    @Bean
    @ConditionalOnMissingBean
    public HttpPollHandler httpPollHandler(HttpCallHandler http) {
        return new HttpPollHandler(http);
    }

    /** {@code http-poll@1}: one run of a polling trigger, served beside {@code http-call@1}, on the same topic. */
    @Bean
    @SuppressWarnings({"rawtypes", "unchecked"})
    public TaskRegistration httpPollTaskRegistration(HttpPollHandler handler, HttpWorkerProperties properties) {
        return new TaskRegistration<>(HttpPollHandler.TASK, 1, properties.getTopic(), HttpPollHandler.Input.class,
                (Class<Map<String, Object>>) (Class) Map.class, handler);
    }

    private static HttpCallMetrics metricsFor(ObjectProvider<io.micrometer.core.instrument.MeterRegistry> registry) {
        try {
            return (target, status, nanos) -> {
                var meters = registry.getIfAvailable();
                if (meters == null) return;
                io.micrometer.core.instrument.Timer.builder("eventconductor.http.calls")
                        .description("HTTP_CALL requests, by connection (or host) and status")
                        .tag("target", target == null ? "unknown" : target)
                        .tag("status", status)
                        .register(meters)
                        .record(java.time.Duration.ofNanos(nanos));
            };
        } catch (NoClassDefFoundError noMicrometer) {
            return HttpCallMetrics.NONE;
        }
    }
}
