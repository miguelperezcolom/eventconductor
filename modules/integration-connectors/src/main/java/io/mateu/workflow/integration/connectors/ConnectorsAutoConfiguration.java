package io.mateu.workflow.integration.connectors;

import io.mateu.workflow.infra.config.MessageApiProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Connectors, wherever {@code integration-connectors} is on the classpath beside the engine: the registry (loaded
 * from {@code classpath*:connectors/**}{@code /*.ecconnector} and {@code workflow.connectors.directories}), the
 * {@link ConnectorResolver} every import path runs, read-only MCP tools and REST.
 * {@code workflow.connectors.enabled=false} leaves it all out — a definition that names an operation then fails
 * its import, loudly.
 */
@AutoConfiguration
@ConditionalOnProperty(name = "workflow.connectors.enabled", havingValue = "true", matchIfMissing = true)
@EnableConfigurationProperties({ConnectorsProperties.class, io.mateu.workflow.integration.specs.SpecsProperties.class,
        io.mateu.workflow.integration.specs.OpenApiTriggerProperties.class})
@Slf4j
public class ConnectorsAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public ConnectorRegistry connectorRegistry(ConnectorsProperties properties) {
        var registry = new ConnectorRegistry();
        int loaded = new ConnectorLoader(registry).load(ConnectorsAutoConfiguration.class.getClassLoader(),
                properties.getDirectories());
        log.info("Connectors: {} loaded{}", loaded, registry.failures().isEmpty() ? ""
                : ", " + registry.failures().size() + " failed (see above)");
        return registry;
    }

    @Bean
    @ConditionalOnMissingBean
    public ConnectorResolver connectorResolver(ConnectorRegistry registry) {
        return new ConnectorResolver(registry);
    }

    /** Finds the documents openapi:/asyncapi: references name (the definition's folder, spec directories, classpath). */
    @Bean
    @ConditionalOnMissingBean
    public io.mateu.workflow.integration.specs.SpecResolver specResolver(
            io.mateu.workflow.integration.specs.SpecsProperties properties) {
        return new io.mateu.workflow.integration.specs.SpecResolver(properties,
                ConnectorsAutoConfiguration.class.getClassLoader());
    }

    /** Expands an HTTP_CALL that names an OpenAPI operation into the plain request, on import. */
    @Bean
    @ConditionalOnMissingBean
    public io.mateu.workflow.integration.specs.OpenApiStepResolver openApiStepResolver(
            io.mateu.workflow.integration.specs.SpecResolver specs) {
        return new io.mateu.workflow.integration.specs.OpenApiStepResolver(specs);
    }

    /** Fills in events, waits and triggers that name an operation of an AsyncAPI document. */
    @Bean
    @ConditionalOnMissingBean
    public io.mateu.workflow.integration.specs.AsyncApiResolver asyncApiResolver(
            io.mateu.workflow.integration.specs.SpecResolver specResolver) {
        return new io.mateu.workflow.integration.specs.AsyncApiResolver(specResolver);
    }

    /** Gives triggers that name an OpenAPI operation the operation's contract (served only when enabled). */
    @Bean
    @ConditionalOnMissingBean
    public io.mateu.workflow.integration.specs.OpenApiTriggerExpander openApiTriggerExpander(
            io.mateu.workflow.integration.specs.SpecResolver specResolver) {
        return new io.mateu.workflow.integration.specs.OpenApiTriggerExpander(specResolver);
    }

    @Bean
    @ConditionalOnMissingBean
    public ConnectorCatalog connectorCatalog(ConnectorRegistry registry) {
        return new ConnectorCatalog(registry);
    }

    @Bean
    @ConditionalOnMissingBean
    public ConnectorMcpTools connectorMcpTools(ConnectorCatalog catalog) {
        return new ConnectorMcpTools(catalog);
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    static class Web {

        @Bean
        @ConditionalOnBean(MessageApiProperties.class)
        ConnectorRestController connectorRestController(ConnectorCatalog catalog, MessageApiProperties apiProperties) {
            return new ConnectorRestController(catalog, apiProperties);
        }

        /** The workflow editor's connector catalogue (operations, inputs, outputs), under the console's rule. */
        @Bean
        @ConditionalOnMissingBean(ConnectorEditorCatalogueController.class)
        ConnectorEditorCatalogueController connectorEditorCatalogueController(ConnectorRegistry registry,
                org.springframework.beans.factory.ObjectProvider<io.mateu.workflow.security.console.ConsoleAccess> access,
                org.springframework.core.env.Environment environment) {
            return new ConnectorEditorCatalogueController(registry, access, environment);
        }

        /** The OpenAPI / AsyncAPI documents the workflow editor's pickers read, under the console's rule. */
        @Bean
        @ConditionalOnMissingBean(io.mateu.workflow.integration.specs.SpecEditorController.class)
        io.mateu.workflow.integration.specs.SpecEditorController specEditorController(
                io.mateu.workflow.integration.specs.SpecResolver specs,
                org.springframework.beans.factory.ObjectProvider<io.mateu.workflow.security.console.ConsoleAccess> access,
                org.springframework.core.env.Environment environment) {
            return new io.mateu.workflow.integration.specs.SpecEditorController(specs, access, environment);
        }

        /**
         * The HTTP endpoints of the definitions' OpenAPI triggers. Only with workflow.openapi-triggers.enabled, and
         * only where the engine's process API is (ProcessOperationsService).
         */
        @Bean
        @ConditionalOnProperty(name = "workflow.openapi-triggers.enabled", havingValue = "true")
        @ConditionalOnBean(io.mateu.workflow.application.services.ProcessOperationsService.class)
        @ConditionalOnMissingBean(io.mateu.workflow.integration.specs.OpenApiTriggerController.class)
        io.mateu.workflow.integration.specs.OpenApiTriggerController openApiTriggerController(
                io.mateu.workflow.application.out.WorkflowDefinitionRepository definitions,
                io.mateu.workflow.application.services.ProcessOperationsService processes,
                org.springframework.beans.factory.ObjectProvider<io.mateu.workflow.application.sync.SyncInvocationService> sync,
                org.springframework.beans.factory.ObjectProvider<io.mateu.workflow.security.CallerResolver> callers,
                io.mateu.workflow.integration.specs.OpenApiTriggerProperties properties) {
            return new io.mateu.workflow.integration.specs.OpenApiTriggerController(definitions, processes, sync, callers, properties);
        }

        /** The Connectors page of the console's Integrations menu. */
        @Bean
        @org.springframework.context.annotation.Scope("prototype")
        @ConditionalOnMissingBean
        io.mateu.workflow.integration.connectors.console.Connectors connectorsPage(ConnectorCatalog catalog) {
            return new io.mateu.workflow.integration.connectors.console.Connectors(catalog);
        }

        @Bean
        io.mateu.workflow.infra.in.ui.ConsoleMenuEntry connectorsMenuEntry() {
            return io.mateu.workflow.infra.in.ui.ConsoleMenuEntry.integration(30, "Connectors",
                    io.mateu.workflow.integration.connectors.console.ConnectorPages.class, "connectors");
        }
    }
}
