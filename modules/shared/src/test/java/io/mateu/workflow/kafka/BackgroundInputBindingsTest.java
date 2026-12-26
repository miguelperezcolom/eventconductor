package io.mateu.workflow.kafka;

import io.mateu.workflow.kafka.BackgroundInputBindingsAutoConfiguration.BrokerAwayDefaults;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.cloud.stream.binder.Binding;
import org.springframework.cloud.stream.binding.Bindable;
import org.springframework.cloud.stream.binding.BindingService;
import org.springframework.cloud.stream.binding.InputBindingLifecycle;
import org.springframework.cloud.stream.config.BindingServiceProperties;
import org.springframework.mock.env.MockEnvironment;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The application starts without waiting for a broker that is down, and gets its consumers when it is back. */
class BackgroundInputBindingsTest {

    private final Consumers consumers = new Consumers();

    private ApplicationContextRunner application(String wait) {
        var properties = new BindingServiceProperties();
        properties.setBindingRetryInterval(1);
        var service = mock(BindingService.class);
        when(service.getBindingServiceProperties()).thenReturn(properties);
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(BackgroundInputBindingsAutoConfiguration.class))
                .withPropertyValues("workflow.kafka.startup-wait=" + wait)
                .withBean(BindingService.class, () -> service)
                .withBean(Bindable.class, () -> consumers)
                .withBean(InputBindingLifecycle.class, () -> new InputBindingLifecycle(service, new HashMap<>()));
    }

    @Test
    void withTheBrokerUpTheConsumersAreBoundWhenTheApplicationHasStarted() {
        application("10s").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(consumers.bound.getCount()).isZero();
            assertThat(consumers.thread).isNotEqualTo(Thread.currentThread());
        });
        assertThat(consumers.unbound).hasValue(1);
    }

    @Test
    void withTheBrokerDownTheApplicationStartsAndTheConsumersAreBoundWhenItIsBack() {
        consumers.broker = new CountDownLatch(1);

        application("100ms").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(consumers.bound.getCount()).isEqualTo(1);

            consumers.broker.countDown();

            assertThat(consumers.bound.await(5, TimeUnit.SECONDS)).isTrue();
        });
        assertThat(consumers.unbound).hasValue(1);
    }

    @Test
    void aMisconfiguredBindingStillFailsTheStart() {
        consumers.failures = 1;

        application("10s").run(context -> assertThat(context).getFailure().hasStackTraceContaining("misconfigured"));

        assertThat(consumers.attempts).hasValue(1);
    }

    @Test
    void aFailureAfterTheApplicationStartedIsRetried() {
        consumers.broker = new CountDownLatch(1);
        consumers.failures = 1;

        application("100ms").run(context -> {
            assertThat(context).hasNotFailed();
            consumers.broker.countDown();
            assertThat(consumers.bound.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(consumers.attempts).hasValue(2);
        });
    }

    @Test
    void anApplicationThatStopsWhileItWaitsForTheBrokerLeavesNothingBehind() throws Exception {
        consumers.broker = new CountDownLatch(1);

        application("100ms").run(context -> assertThat(context).hasNotFailed());

        consumers.thread.join(5000);
        assertThat(consumers.thread.isAlive()).isFalse();
        assertThat(consumers.attempts).hasValue(1);
    }

    @Test
    void zeroLeavesSpringCloudStreamAsItIs() {
        application("0").run(context -> {
            assertThat(context.getBean(InputBindingLifecycle.class)).isExactlyInstanceOf(InputBindingLifecycle.class);
            assertThat(consumers.thread).isEqualTo(Thread.currentThread());
        });
    }

    @Test
    void theDefaultsForABrokerThatIsAwayGiveWayToTheApplications() {
        var environment = new MockEnvironment();

        new BrokerAwayDefaults().postProcessEnvironment(environment, null);
        assertThat(environment.getProperty(BrokerAwayDefaults.ADMIN_CLIENT_LEVEL)).isEqualTo("WARN");
        assertThat(environment.getProperty(BrokerAwayDefaults.HEALTH_TIMEOUT)).isEqualTo("5");

        environment.setProperty(BrokerAwayDefaults.ADMIN_CLIENT_LEVEL, "INFO");
        assertThat(environment.getProperty(BrokerAwayDefaults.ADMIN_CLIENT_LEVEL)).isEqualTo("INFO");
    }

    /** What a function's consumers are to the lifecycle: something to bind, that waits while the broker is away. */
    private static class Consumers implements Bindable {

        final AtomicInteger attempts = new AtomicInteger();
        final AtomicInteger unbound = new AtomicInteger();
        final CountDownLatch bound = new CountDownLatch(1);
        volatile CountDownLatch broker = new CountDownLatch(0);
        volatile int failures;
        volatile Thread thread;

        @Override
        public Collection<Binding<Object>> createAndBindInputs(BindingService service) {
            thread = Thread.currentThread();
            attempts.incrementAndGet();
            try {
                broker.await();
            } catch (InterruptedException e) {
                // As the binder does: the binding is left for the retry.
                return List.of();
            }
            if (failures-- > 0) {
                throw new IllegalStateException("misconfigured");
            }
            bound.countDown();
            return List.of();
        }

        @Override
        public void unbindInputs(BindingService service) {
            if (bound.getCount() == 0) {
                unbound.incrementAndGet();
            }
        }
    }
}
