package io.mateu.workflow.trigger.camel;

import io.mateu.workflow.application.services.InboundEventService;
import org.apache.camel.CamelContext;
import org.apache.camel.Consumer;
import org.apache.camel.Endpoint;
import org.apache.camel.Processor;
import org.apache.camel.Producer;
import org.apache.camel.impl.DefaultCamelContext;
import org.apache.camel.support.DefaultComponent;
import org.apache.camel.support.DefaultConsumer;
import org.apache.camel.support.DefaultEndpoint;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.net.ConnectException;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.mock;

/**
 * A trigger's consumer that cannot start (its broker is down) is the business of the context's route controller:
 * a supervising one starts it again as it is told to, and Camel's ordinary one fails the application.
 */
class CamelTriggersRouteControllerTest {

    /** {@code broker:<name>?}: a consumer whose first starts fail, as many as {@link #failures} says. */
    static class Broker extends DefaultComponent {
        final Map<String, Integer> failures;
        final Map<String, AtomicInteger> starts = new ConcurrentHashMap<>();

        Broker(Map<String, Integer> failures) {
            this.failures = failures;
        }

        int starts(String name) {
            return starts.computeIfAbsent(name, n -> new AtomicInteger()).get();
        }

        @Override
        protected Endpoint createEndpoint(String uri, String name, Map<String, Object> parameters) {
            return new DefaultEndpoint(uri, this) {
                @Override
                public Producer createProducer() {
                    throw new UnsupportedOperationException();
                }

                @Override
                public Consumer createConsumer(Processor processor) {
                    return new DefaultConsumer(this, processor) {
                        @Override
                        protected void doStart() throws Exception {
                            starts(name);
                            if (starts.get(name).incrementAndGet() <= failures.getOrDefault(name, 0)) {
                                throw new ConnectException("broker down");
                            }
                            super.doStart();
                        }
                    };
                }
            };
        }
    }

    final Broker broker = new Broker(Map.of("orders", 2));
    final DefaultCamelContext camel = new DefaultCamelContext();
    final ApplicationReadyEvent ready = new ApplicationReadyEvent(new SpringApplication(), new String[0], null, null);

    final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(CamelTriggersAutoConfiguration.class))
            .withBean(InboundEventService.class, () -> mock(InboundEventService.class))
            .withBean(CamelContext.class, () -> {
                camel.addComponent("broker", broker);
                camel.start();
                return camel;
            }, definition -> definition.setDestroyMethodName("stop"))
            .withPropertyValues("workflow.camel.triggers.orders.from=broker:orders",
                    "workflow.camel.triggers.orders.destination=orders",
                    "workflow.camel.triggers.stays.from=broker:stays",
                    "workflow.camel.triggers.stays.destination=stays");

    private boolean started(String name) {
        var status = camel.getRouteController().getRouteStatus(CamelTriggerRoutes.ROUTE_PREFIX + name);
        return status != null && status.isStarted();
    }

    @ParameterizedTest
    @ValueSource(longs = {0, 100})
    void aSupervisedRouteThatDoesNotStartIsTriedAgainAndTheOthersStart(long initialDelay) {
        var supervising = camel.getRouteController().supervising();
        supervising.setInitialDelay(initialDelay);
        supervising.setBackOffDelay(200);
        runner.run(context -> {
            assertThat(broker.starts("orders") + broker.starts("stays")).as("before the application is ready").isZero();
            context.publishEvent(ready);
            await().atMost(Duration.ofSeconds(20)).until(() -> started("orders") && started("stays"));
            assertThat(broker.starts("orders")).isEqualTo(3);
            assertThat(broker.starts("stays")).isEqualTo(1);
        });
    }

    /** The application's policy decides how long: after its attempts the route stays stopped. */
    @Test
    void theSupervisionsOwnLimitIsKept() {
        var supervising = camel.getRouteController().supervising();
        supervising.setBackOffDelay(50);
        supervising.setBackOffMaxAttempts(1);
        runner.run(context -> {
            context.publishEvent(ready);
            await().atMost(Duration.ofSeconds(20)).until(() -> started("stays") && !supervising.getExhaustedRoutes().isEmpty());
            assertThat(started("orders")).isFalse();
            assertThat(broker.starts("orders")).isEqualTo(2);
        });
    }

    @Test
    void aRouteLeftOutOfTheSupervisionFailsTheApplicationAsWithoutIt() {
        camel.getRouteController().supervising().setExcludeRoutes(CamelTriggerRoutes.ROUTE_PREFIX + "orders");
        runner.run(context -> assertThatThrownBy(() -> context.publishEvent(ready)).hasStackTraceContaining("broker down"));
    }

    @Test
    void withCamelsOrdinaryControllerItFailsTheApplication() {
        runner.run(context -> assertThatThrownBy(() -> context.publishEvent(ready)).hasStackTraceContaining("broker down"));
    }

    @Test
    void aContextToldNotToStartItsRoutesDoesNotStartThese() {
        camel.setAutoStartup(false);
        runner.run(context -> {
            context.publishEvent(ready);
            assertThat(camel.getRoute(CamelTriggerRoutes.ROUTE_PREFIX + "orders")).isNotNull();
            assertThat(started("orders") || started("stays")).isFalse();
        });
    }
}
