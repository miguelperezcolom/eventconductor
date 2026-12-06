package io.mateu.workflow.integration.credentials;

import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.infra.config.MessageApiProperties;
import io.mateu.workflow.schema.ManagedSchema;
import io.mateu.workflow.schema.ManagedSchemaInitializer;
import io.mateu.workflow.security.CallerResolver;
import io.mateu.workflow.worker.api.credentials.CredentialResolver;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;

/**
 * The credential store, wherever {@code integration-credentials} is on the classpath beside the engine.
 * {@code workflow.credentials.enabled=false} leaves it out; without a master key it is present but disabled
 * (lists, refuses to create or resolve). Persistence: the engine's database when there is a data source
 * (its own migrations and history table, {@code flyway_credentials_history}), else memory.
 */
@AutoConfiguration
@ConditionalOnProperty(name = "workflow.credentials.enabled", havingValue = "true", matchIfMissing = true)
@EnableConfigurationProperties(CredentialsProperties.class)
@Slf4j
public class CredentialsAutoConfiguration {

    static final String LOCATION = "classpath:db/migration/credentials";
    static final String HISTORY_TABLE = "flyway_credentials_history";

    @Bean
    @ConditionalOnMissingBean
    public CredentialKeyProviderHolder credentialKeyProviderHolder(CredentialsProperties properties,
                                                                   ObjectProvider<CredentialKeyProvider> custom) {
        var provider = custom.getIfAvailable();
        if (provider == null && !properties.getKeys().isEmpty()) {
            provider = new MasterKeyCredentialKeyProvider(properties.getActiveKey(), properties.getKeys());
        } else if (provider == null && properties.getMasterKey() != null && !properties.getMasterKey().isBlank()) {
            provider = MasterKeyCredentialKeyProvider.of(properties.getMasterKey());
        }
        if (provider == null) {
            log.warn("The credential store (integration-credentials) is DISABLED: no workflow.credentials.master-key."
                    + " HTTP_CALL steps that name a credential will fail. Set it to 32 random bytes, base64"
                    + " (openssl rand -base64 32), from a secret.");
        }
        return new CredentialKeyProviderHolder(provider);
    }

    /** Holds the key provider, or nothing when the store is disabled (a null bean is not allowed). */
    public record CredentialKeyProviderHolder(CredentialKeyProvider provider) {
    }

    @Bean
    @ConditionalOnMissingBean
    public CredentialRepository credentialRepository(CredentialsProperties properties, ObjectProvider<DataSource> dataSources) {
        var mode = properties.getPersistence() == null ? "auto" : properties.getPersistence();
        var dataSource = dataSources.getIfAvailable();
        if ("memory".equals(mode) || ("auto".equals(mode) && dataSource == null)) {
            log.info("Credentials are kept in memory: they are lost when this process stops.");
            return new InMemoryCredentialRepository();
        }
        if (dataSource == null) {
            throw new IllegalStateException("workflow.credentials.persistence=jdbc needs a data source.");
        }
        return new JdbcCredentialRepository(new JdbcTemplate(dataSource));
    }

    @Bean
    @ConditionalOnMissingBean
    public CredentialService credentialService(CredentialRepository repository, CredentialKeyProviderHolder keys,
                                               ObjectProvider<WorkflowDefinitionRepository> definitions) {
        var cipher = keys.provider() == null ? null : new CredentialCipher(keys.provider());
        var repo = definitions.getIfAvailable();
        java.util.function.Function<String, java.util.List<String>> usage = repo == null
                ? name -> java.util.List.of() : new DefinitionCredentialUsage(repo);
        return new CredentialService(repository, cipher, usage,
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build(),
                Clock.systemUTC());
    }

    @Bean
    @ConditionalOnMissingBean(CredentialResolver.class)
    public CredentialResolver storeCredentialResolver(CredentialService service) {
        return new StoreCredentialResolver(service);
    }

    @Bean
    @ConditionalOnMissingBean
    public CredentialMcpTools credentialMcpTools(CredentialService service) {
        return new CredentialMcpTools(service);
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    static class Web {

        @Bean
        @ConditionalOnBean(MessageApiProperties.class)
        CredentialRestController credentialRestController(CredentialService service, MessageApiProperties apiProperties,
                                                          ObjectProvider<CallerResolver> callerResolver) {
            return new CredentialRestController(service, apiProperties, callerResolver);
        }

        @Bean
        CredentialAccessController credentialAccessController(CredentialService service, CredentialsProperties properties) {
            return new CredentialAccessController(service, properties);
        }
    }

    /** The store's tables, applied by its own Flyway over its own history table, as the engine's are. */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "org.flywaydb.core.Flyway")
    static class Schema {

        @Bean
        @ConditionalOnProperty(prefix = "workflow.schema", name = "enabled", matchIfMissing = true)
        ManagedSchemaInitializer credentialsSchemaInitializer(ObjectProvider<DataSource> dataSources) {
            return new ManagedSchemaInitializer(new ManagedSchema("credentials", LOCATION, HISTORY_TABLE), dataSources);
        }
    }
}
