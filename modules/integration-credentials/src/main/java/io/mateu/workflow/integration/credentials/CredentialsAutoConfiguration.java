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
    public CredentialRepository credentialRepository(CredentialsProperties properties, ObjectProvider<DataSource> dataSources,
                                                     org.springframework.beans.factory.BeanFactory beans) {
        var dataSource = dataSources.getIfAvailable();
        if (useMongo(properties, dataSource, beans)) {
            return MongoStores.credentials(beans);
        }
        if (useMemory(properties, dataSource)) {
            log.info("Credentials are kept in memory: they are lost when this process stops.");
            return new InMemoryCredentialRepository();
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

    @Bean
    @ConditionalOnMissingBean
    public OAuth2Repository oauth2Repository(CredentialsProperties properties, ObjectProvider<DataSource> dataSources,
                                             org.springframework.beans.factory.BeanFactory beans) {
        var dataSource = dataSources.getIfAvailable();
        if (useMongo(properties, dataSource, beans)) {
            return MongoStores.oauth2(beans);
        }
        if (useMemory(properties, dataSource)) {
            return new InMemoryOAuth2Repository();
        }
        return new JdbcOAuth2Repository(new JdbcTemplate(dataSource));
    }

    /** OAuth2 apps, consent flows and the engine-owned refresh of authorization-code credentials. */
    @Bean
    @ConditionalOnMissingBean
    public OAuth2Service oauth2Service(CredentialService credentials, OAuth2Repository repository,
                                       CredentialsProperties properties) {
        return new OAuth2Service(credentials, repository,
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build(),
                properties.getOauth2());
    }

    @Bean
    @ConditionalOnMissingBean
    public OAuth2McpTools oauth2McpTools(OAuth2Service service) {
        return new OAuth2McpTools(service);
    }

    /**
     * {@code mongo}, or {@code auto} with no data source and a MongoDB the application configured (the engine on
     * {@code workflow.persistence=mongo}).
     */
    private static boolean useMongo(CredentialsProperties properties, DataSource dataSource,
                                    org.springframework.beans.factory.BeanFactory beans) {
        var mode = properties.getPersistence() == null ? "auto" : properties.getPersistence();
        boolean available = MongoStores.available(beans);
        if ("mongo".equals(mode)) {
            if (!available) {
                throw new IllegalStateException("workflow.credentials.persistence=mongo needs spring-boot-starter-data-mongodb "
                        + "and a configured MongoDB.");
            }
            return true;
        }
        return "auto".equals(mode) && dataSource == null && available;
    }

    /** Kept apart so this class loads without the MongoDB driver on the classpath. */
    static final class MongoStores {

        static boolean available(org.springframework.beans.factory.BeanFactory beans) {
            return org.springframework.util.ClassUtils.isPresent("org.springframework.data.mongodb.core.MongoTemplate", null)
                    && template(beans) != null;
        }

        private static Object template(org.springframework.beans.factory.BeanFactory beans) {
            return beans.getBeanProvider(org.springframework.data.mongodb.core.MongoTemplate.class).getIfAvailable();
        }

        static CredentialRepository credentials(org.springframework.beans.factory.BeanFactory beans) {
            return new MongoCredentialRepository((org.springframework.data.mongodb.core.MongoTemplate) template(beans));
        }

        static OAuth2Repository oauth2(org.springframework.beans.factory.BeanFactory beans) {
            return new MongoOAuth2Repository((org.springframework.data.mongodb.core.MongoTemplate) template(beans));
        }
    }

    private static boolean useMemory(CredentialsProperties properties, DataSource dataSource) {
        var mode = properties.getPersistence() == null ? "auto" : properties.getPersistence();
        if ("memory".equals(mode) || ("auto".equals(mode) && dataSource == null)) {
            return true;
        }
        if (dataSource == null) {
            throw new IllegalStateException("workflow.credentials.persistence=jdbc needs a data source.");
        }
        return false;
    }

    /**
     * {@code workflow.credentials.oauth2.refresh{outcome}} — every refresh attempt, by outcome (refreshed, rotated,
     * needs_reauth, unreachable…) — and {@code workflow.credentials.needs.reauth}, the credentials waiting for a
     * person. When the application has a Micrometer registry.
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "io.micrometer.core.instrument.MeterRegistry")
    static class Metrics {

        @Bean
        org.springframework.beans.factory.SmartInitializingSingleton credentialMetrics(
                ObjectProvider<io.micrometer.core.instrument.MeterRegistry> registries, CredentialService credentials,
                OAuth2Service oauth2) {
            return () -> {
                var registry = registries.getIfAvailable();
                if (registry == null) {
                    return;
                }
                oauth2.onRefresh(outcome -> registry.counter("workflow.credentials.oauth2.refresh", "outcome", outcome).increment());
                io.micrometer.core.instrument.Gauge.builder("workflow.credentials.needs.reauth", credentials,
                                service -> service.list().stream()
                                        .filter(c -> c.status() == CredentialStatus.NEEDS_REAUTH).count())
                        .description("Credentials that need a person to re-authorise or rotate them").register(registry);
            };
        }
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

        // An app that component-scans io.mateu.workflow (the standalone orchestrator) has already registered the
        // OAuth2 controllers under their scanned names ("OAuth2RestController"), which differ from these methods'
        // — without the guard both would map the same paths.
        @Bean
        @ConditionalOnBean(MessageApiProperties.class)
        @ConditionalOnMissingBean(OAuth2RestController.class)
        OAuth2RestController oauth2RestController(OAuth2Service service, MessageApiProperties apiProperties,
                                                  ObjectProvider<CallerResolver> callerResolver) {
            return new OAuth2RestController(service, apiProperties, callerResolver);
        }

        @Bean
        @ConditionalOnMissingBean(OAuth2CallbackController.class)
        OAuth2CallbackController oauth2CallbackController(OAuth2Service service, CredentialsProperties properties,
                                                          ObjectProvider<CallerResolver> callerResolver) {
            return new OAuth2CallbackController(service, properties, callerResolver);
        }

        @Bean
        CredentialAccessController credentialAccessController(CredentialService service, CredentialsProperties properties) {
            return new CredentialAccessController(service, properties);
        }
    }

    /**
     * The Credentials and OAuth2 apps pages of the console's Integrations menu. Not component-scanned (no
     * stereotype on the classes), so an app that scans io.mateu.workflow does not get them twice.
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    @ConditionalOnClass(name = "io.mateu.core.infra.declarative.orchestrators.crud.Crud")
    static class Console {

        @Bean
        @ConditionalOnMissingBean
        io.mateu.workflow.integration.credentials.console.PendingConsents pendingConsents() {
            return new io.mateu.workflow.integration.credentials.console.PendingConsents(Clock.systemUTC());
        }

        @Bean
        @org.springframework.context.annotation.Scope("prototype")
        @ConditionalOnMissingBean
        io.mateu.workflow.integration.credentials.console.Credentials credentialsPage(CredentialService service,
                ObjectProvider<io.mateu.workflow.integration.credentials.console.CredentialDetailView> detailView,
                ObjectProvider<CallerResolver> callerResolver, ObjectProvider<OAuth2Service> oauth2,
                io.mateu.workflow.integration.credentials.console.PendingConsents pendingConsents) {
            return new io.mateu.workflow.integration.credentials.console.Credentials(service, detailView,
                    callerResolver, oauth2, pendingConsents);
        }

        @Bean
        @org.springframework.context.annotation.Scope("prototype")
        @ConditionalOnMissingBean
        io.mateu.workflow.integration.credentials.console.CredentialDetailView credentialDetailView(
                CredentialService service, ObjectProvider<OAuth2Service> oauth2,
                ObjectProvider<CallerResolver> callerResolver) {
            return new io.mateu.workflow.integration.credentials.console.CredentialDetailView(service, oauth2,
                    callerResolver);
        }

        @Bean
        @org.springframework.context.annotation.Scope("prototype")
        @ConditionalOnMissingBean
        io.mateu.workflow.integration.credentials.console.OAuth2Apps oauth2AppsPage(OAuth2Service oauth2,
                ObjectProvider<io.mateu.workflow.integration.credentials.console.OAuth2AppDetailView> detailView,
                ObjectProvider<CallerResolver> callerResolver) {
            return new io.mateu.workflow.integration.credentials.console.OAuth2Apps(oauth2, detailView, callerResolver);
        }

        @Bean
        @org.springframework.context.annotation.Scope("prototype")
        @ConditionalOnMissingBean
        io.mateu.workflow.integration.credentials.console.OAuth2AppDetailView oauth2AppDetailView(OAuth2Service oauth2,
                ObjectProvider<CallerResolver> callerResolver) {
            return new io.mateu.workflow.integration.credentials.console.OAuth2AppDetailView(oauth2, callerResolver);
        }

        @Bean
        io.mateu.workflow.infra.in.ui.ConsoleMenuEntry credentialsMenuEntry() {
            return io.mateu.workflow.infra.in.ui.ConsoleMenuEntry.integration(10, "Credentials",
                    io.mateu.workflow.integration.credentials.console.CredentialPages.class, "credentials");
        }

        @Bean
        io.mateu.workflow.infra.in.ui.ConsoleMenuEntry oauth2AppsMenuEntry() {
            return io.mateu.workflow.infra.in.ui.ConsoleMenuEntry.integration(20, "OAuth2 apps",
                    io.mateu.workflow.integration.credentials.console.CredentialPages.class, "oauth2Apps");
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
