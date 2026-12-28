package io.mateu.workflow.trigger.camel;

import io.mateu.workflow.application.services.InboundEventService;
import org.apache.camel.CamelContext;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class CamelTriggersAutoConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(CamelTriggersAutoConfiguration.class));

    @Test
    void eachTriggerIsARouteWhereTheEngineRuns() {
        runner.withBean(InboundEventService.class, () -> mock(InboundEventService.class))
                .withPropertyValues("workflow.camel.triggers.orders.from=seda:orders",
                        "workflow.camel.triggers.orders.destination=orders", "workflow.schedulers.background=false")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(CamelTriggersAutoConfiguration.CamelTriggers.class).names())
                            .containsExactly("orders");
                    assertThat(context.getBean(CamelContext.class).getRoute(CamelTriggerRoutes.ROUTE_PREFIX + "orders"))
                            .isNotNull();
                });
    }

    /** Until then the definitions may not be imported, and a consumed message would start nothing. */
    @Test
    void aRouteConsumesOnceTheApplicationIsReadyAndNotWithTheBackgroundOff() {
        var ready = new org.springframework.boot.context.event.ApplicationReadyEvent(
                new org.springframework.boot.SpringApplication(), new String[0], null, null);
        var id = CamelTriggerRoutes.ROUTE_PREFIX + "orders";
        var configured = runner.withBean(InboundEventService.class, () -> mock(InboundEventService.class))
                .withPropertyValues("workflow.camel.triggers.orders.from=seda:orders",
                        "workflow.camel.triggers.orders.destination=orders");
        configured.run(context -> {
            var routes = context.getBean(CamelContext.class).getRouteController();
            assertThat(routes.getRouteStatus(id)).isNull();
            context.publishEvent(ready);
            assertThat(routes.getRouteStatus(id).isStarted()).isTrue();
        });
        configured.withPropertyValues("workflow.schedulers.background=false").run(context -> {
            context.publishEvent(ready);
            assertThat(context.getBean(CamelContext.class).getRouteController().getRouteStatus(id).isStarted()).isFalse();
        });
    }

    @Test
    void withoutTriggersOrWithoutTheEngineNothingStarts() {
        runner.withBean(InboundEventService.class, () -> mock(InboundEventService.class))
                .run(context -> assertThat(context).doesNotHaveBean(CamelContext.class));
        runner.withPropertyValues("workflow.camel.triggers.orders.from=seda:orders",
                        "workflow.camel.triggers.orders.destination=orders")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(CamelContext.class);
                    assertThat(context).doesNotHaveBean(CamelTriggersAutoConfiguration.CamelTriggers.class);
                });
    }

    @Test
    void aTriggerWhoseComponentIsMissingFailsTheStartup() {
        runner.withBean(InboundEventService.class, () -> mock(InboundEventService.class))
                .withPropertyValues("workflow.camel.triggers.orders.from=jms:queue:orders",
                        "workflow.camel.triggers.orders.destination=orders")
                .run(context -> assertThat(context).hasFailed()
                        .getFailure().rootCause().hasMessageContaining("classpath"));
    }
}
