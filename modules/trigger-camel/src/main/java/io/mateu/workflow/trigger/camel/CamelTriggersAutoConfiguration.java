package io.mateu.workflow.trigger.camel;

import io.mateu.workflow.application.services.InboundEventService;
import io.mateu.workflow.infra.in.scheduler.SchedulerPass;
import org.apache.camel.CamelContext;
import org.apache.camel.RoutesBuilder;
import org.apache.camel.impl.DefaultCamelContext;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.type.AnnotatedTypeMetadata;

import java.util.List;
import java.util.Map;

/**
 * Adds a route per trigger under {@code workflow.camel.triggers}, handing each message to the engine's
 * {@link InboundEventService} — where the engine runs, as {@code inbound-events-kafka} and
 * {@code trigger-files} do. It uses the application's {@link CamelContext} (or worker-camel's) when there
 * is one, and starts its own otherwise. No triggers → nothing started.
 * {@code workflow.schedulers.background=false} adds the routes without starting their consumers.
 */
@AutoConfiguration(after = io.mateu.workflow.autoconfigure.WorkflowEngineAutoConfiguration.class,
        afterName = "io.mateu.workflow.worker.camel.CamelWorkerAutoConfiguration")
@Conditional(CamelTriggersAutoConfiguration.OnCamelTriggers.class)
@EnableConfigurationProperties(CamelTriggersProperties.class)
public class CamelTriggersAutoConfiguration {

    /** The configured trigger routes, added to the context (not a {@link RoutesBuilder} bean on purpose). */
    public static final class CamelTriggers {
        private final CamelTriggerRoutes routes;

        CamelTriggers(CamelTriggerRoutes routes) {
            this.routes = routes;
        }

        public List<String> names() {
            return routes.names();
        }
    }

    @Bean(destroyMethod = "stop")
    @ConditionalOnBean(InboundEventService.class)
    @ConditionalOnMissingBean(CamelContext.class)
    public CamelContext triggerCamelContext(ObjectProvider<RoutesBuilder> routes) throws Exception {
        var camel = new DefaultCamelContext();
        camel.getCamelContextExtension().setName("eventconductor-camel");
        for (var builder : routes.orderedStream().toList()) {
            camel.addRoutes(builder);
        }
        camel.start();
        return camel;
    }

    @Bean
    @ConditionalOnBean(InboundEventService.class)
    @ConditionalOnMissingBean
    public CamelTriggers camelTriggers(CamelTriggersProperties properties, InboundEventService inbound, CamelContext camel,
                                       @Value("${" + SchedulerPass.BACKGROUND_PROPERTY + ":true}") boolean background) throws Exception {
        var routes = new CamelTriggerRoutes(properties.getTriggers(), inbound::receive, background);
        routes.addTo(camel);
        return new CamelTriggers(routes);
    }

    /** Matches when at least one {@code workflow.camel.triggers.<name>} is configured. */
    static class OnCamelTriggers implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return !Binder.get(context.getEnvironment())
                    .bind("workflow.camel.triggers", Bindable.mapOf(String.class, Object.class))
                    .orElse(Map.of()).isEmpty();
        }
    }
}
