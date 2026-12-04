package io.mateu.workflow.worker.camel;

import io.mateu.workflow.worker.api.TaskRegistration;
import org.apache.camel.CamelContext;
import org.apache.camel.ProducerTemplate;
import org.apache.camel.RoutesBuilder;
import org.apache.camel.impl.DefaultCamelContext;
import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.beans.factory.support.BeanDefinitionRegistryPostProcessor;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.env.Environment;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Serves each endpoint under {@code workflow.camel.endpoints} as task {@code camel-<name>@1}: one
 * {@link TaskRegistration} bean per endpoint, collected by the worker transport on the classpath.
 *
 * <p>Camel runs in a {@link CamelContext} of its own (or the application's, when it defines one), with the
 * application's {@link RoutesBuilder} beans added — so {@code uri: direct:enrich} runs a route the
 * application wrote. No endpoints → no Camel started and nothing registered; {@code workflow.camel.enabled=false} leaves the
 * module out.
 */
@AutoConfiguration
@ConditionalOnProperty(name = "workflow.camel.enabled", havingValue = "true", matchIfMissing = true)
@EnableConfigurationProperties(CamelWorkerProperties.class)
public class CamelWorkerAutoConfiguration {

    /** The handlers, by endpoint name. */
    public static final class CamelEndpoints implements AutoCloseable {
        private final Map<String, CamelSendHandler> handlers = new LinkedHashMap<>();
        private final CamelWorkerProperties properties;
        private final ProducerTemplate producer;

        public CamelEndpoints(CamelWorkerProperties properties, CamelContext camel) {
            this.properties = properties;
            this.producer = camel.createProducerTemplate();
            properties.getEndpoints().forEach((name, endpoint) -> {
                if (!name.matches("[a-z0-9][a-z0-9-]*")) {
                    throw new IllegalArgumentException("workflow.camel.endpoints." + name
                            + ": an endpoint name is lower case letters, digits and '-' (it becomes task camel-" + name + "@1)");
                }
                handlers.put(name, new CamelSendHandler(name, endpoint, camel, producer));
            });
        }

        public CamelSendHandler handler(String name) {
            return handlers.get(name);
        }

        @SuppressWarnings({"rawtypes", "unchecked"})
        public TaskRegistration<Map<String, Object>, Map<String, Object>> registration(String name) {
            var handler = handlers.get(name);
            if (handler == null) {
                throw new IllegalArgumentException("no camel endpoint '" + name + "'");
            }
            return new TaskRegistration<>("camel-" + name, 1, properties.getTopic(),
                    (Class<Map<String, Object>>) (Class) Map.class, (Class<Map<String, Object>>) (Class) Map.class, handler);
        }

        @Override
        public void close() throws Exception {
            producer.close();
        }
    }

    /** The worker's own Camel, started with the application's routes; stopped with the application. */
    @Bean(destroyMethod = "stop")
    @Conditional(OnCamelEndpoints.class)
    @ConditionalOnMissingBean(CamelContext.class)
    public CamelContext camelContext(ObjectProvider<RoutesBuilder> routes) throws Exception {
        var camel = new DefaultCamelContext();
        camel.getCamelContextExtension().setName("eventconductor-camel");
        for (var builder : (List<RoutesBuilder>) routes.orderedStream().toList()) {
            camel.addRoutes(builder);
        }
        camel.start();
        return camel;
    }

    @Bean(destroyMethod = "close")
    @Conditional(OnCamelEndpoints.class)
    @ConditionalOnMissingBean
    public CamelEndpoints camelEndpoints(CamelWorkerProperties properties, CamelContext camel) {
        return new CamelEndpoints(properties, camel);
    }

    /** One task registration per configured endpoint, named {@code camelEndpoint.<name>}. */
    @Bean
    public static BeanDefinitionRegistryPostProcessor camelEndpointTaskRegistrations(Environment environment) {
        return registry -> {
            var endpoints = Binder.get(environment)
                    .bind("workflow.camel.endpoints", Bindable.mapOf(String.class, Object.class))
                    .orElse(Map.of());
            var factory = (BeanFactory) registry;
            for (var name : endpoints.keySet()) {
                ((BeanDefinitionRegistry) registry).registerBeanDefinition("camelEndpoint." + name,
                        new RootBeanDefinition(TaskRegistration.class,
                                () -> factory.getBean(CamelEndpoints.class).registration(name)));
            }
        };
    }
}
