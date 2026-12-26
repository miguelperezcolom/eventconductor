package io.mateu.workflow.kafka;

import org.springframework.beans.factory.config.AutowireCapableBeanFactory;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.cloud.stream.binding.BindingService;
import org.springframework.cloud.stream.binding.InputBindingLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.Environment;
import org.springframework.core.env.MapPropertySource;

import java.time.Duration;
import java.util.Map;

/**
 * Puts {@link BackgroundInputBindings} in the place of Spring Cloud Stream's own start of the consumers.
 * {@code workflow.kafka.startup-wait} is how long the application's start waits for the broker; {@code 0} leaves
 * Spring Cloud Stream's behaviour as it is.
 */
@AutoConfiguration
@ConditionalOnClass(name = "org.springframework.cloud.stream.binding.InputBindingLifecycle")
public class BackgroundInputBindingsAutoConfiguration {

    static final String STARTUP_WAIT = "workflow.kafka.startup-wait";

    @Bean
    static BeanPostProcessor eventconductorBackgroundInputBindings(AutowireCapableBeanFactory beans,
                                                                   Environment environment) {
        return new Replacement(beans, environment);
    }

    private record Replacement(AutowireCapableBeanFactory beans, Environment environment) implements BeanPostProcessor {

        @Override
        public Object postProcessBeforeInitialization(Object bean, String beanName) {
            // The exact class: an application with a lifecycle of its own keeps it.
            if (bean.getClass() != InputBindingLifecycle.class) {
                return bean;
            }
            var wait = DurationStyle.detectAndParse(environment.getProperty(STARTUP_WAIT, "10s"));
            if (wait.isZero() || wait.isNegative()) {
                return bean;
            }
            var bindingService = beans.getBean(BindingService.class);
            var retry = Duration.ofSeconds(Math.max(1,
                    bindingService.getBindingServiceProperties().getBindingRetryInterval()));
            var replacement = new BackgroundInputBindings(bindingService, wait, retry);
            // Its superclass has the context injected in a field.
            beans.autowireBean(replacement);
            return replacement;
        }
    }

    /**
     * Two defaults for while the broker is away, of the lowest precedence: what the application sets wins.
     * <ul>
     * <li>The Kafka admin client logs the same INFO line about a thousand times a second ("Rebootstrapping with
     * Cluster…"). What tells of the broker, {@code NetworkClient}'s warnings, stays.
     * <li>{@code /actuator/health} asks the broker and waits a minute for its answer; five seconds here.
     * </ul>
     */
    public static class BrokerAwayDefaults implements EnvironmentPostProcessor, Ordered {

        static final String ADMIN_CLIENT_LEVEL =
                "logging.level.org.apache.kafka.clients.admin.internals.AdminMetadataManager";
        static final String HEALTH_TIMEOUT = "spring.cloud.stream.kafka.binder.health-timeout";

        private static final String NAME = "eventconductor-broker-away-defaults";

        @Override
        public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
            if (!environment.getPropertySources().contains(NAME)) {
                environment.getPropertySources().addLast(new MapPropertySource(NAME,
                        Map.of(ADMIN_CLIENT_LEVEL, "WARN", HEALTH_TIMEOUT, "5")));
            }
        }

        @Override
        public int getOrder() {
            return Ordered.LOWEST_PRECEDENCE;
        }
    }
}
