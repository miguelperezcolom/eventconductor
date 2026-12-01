package io.mateu.workflow.worker.sql;

import io.mateu.workflow.worker.api.TaskRegistration;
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
import org.springframework.context.EnvironmentAware;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;
import org.springframework.core.io.ResourceLoader;

import javax.sql.DataSource;
import java.util.Map;

/**
 * Serves each job under {@code workflow.sql.jobs} as task {@code sql-<name>@1}: one
 * {@link TaskRegistration} bean per job, collected by the worker transport on the classpath like
 * {@code http-call@1}. No jobs configured → nothing registered. {@code workflow.sql.enabled=false}
 * leaves the module out entirely.
 */
@AutoConfiguration(afterName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
@ConditionalOnProperty(name = "workflow.sql.enabled", havingValue = "true", matchIfMissing = true)
@EnableConfigurationProperties(SqlWorkerProperties.class)
public class SqlWorkerAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public SqlJobs sqlJobs(SqlWorkerProperties properties, ObjectProvider<DataSource> dataSource,
                           ResourceLoader resources,
                           ObjectProvider<io.micrometer.core.instrument.MeterRegistry> registry) {
        return new SqlJobs(properties, dataSource::getIfAvailable, resources, metricsFor(registry));
    }

    /** One task registration per configured job, named {@code sqlJob.<name>}. */
    @Bean
    public static BeanDefinitionRegistryPostProcessor sqlJobTaskRegistrations(Environment environment) {
        return new JobRegistrations(environment);
    }

    static final class JobRegistrations implements BeanDefinitionRegistryPostProcessor, EnvironmentAware {

        private Environment environment;

        JobRegistrations(Environment environment) {
            this.environment = environment;
        }

        @Override
        public void setEnvironment(Environment environment) {
            this.environment = environment;
        }

        @Override
        public void postProcessBeanDefinitionRegistry(BeanDefinitionRegistry registry) {
            var jobs = Binder.get(environment)
                    .bind("workflow.sql.jobs", Bindable.mapOf(String.class, Object.class))
                    .orElse(Map.of());
            var factory = (BeanFactory) registry;
            for (var name : jobs.keySet()) {
                var definition = new RootBeanDefinition(TaskRegistration.class,
                        () -> factory.getBean(SqlJobs.class).registration(name));
                registry.registerBeanDefinition("sqlJob." + name, definition);
            }
        }
    }

    private static SqlJobMetrics metricsFor(ObjectProvider<io.micrometer.core.instrument.MeterRegistry> registry) {
        try {
            return (job, outcome, nanos) -> {
                var meters = registry.getIfAvailable();
                if (meters == null) return;
                io.micrometer.core.instrument.Timer.builder("eventconductor.sql.jobs")
                        .description("SQL jobs run as tasks, by job and outcome")
                        .tag("job", job)
                        .tag("outcome", outcome)
                        .register(meters)
                        .record(java.time.Duration.ofNanos(nanos));
            };
        } catch (NoClassDefFoundError noMicrometer) {
            return SqlJobMetrics.NONE;
        }
    }
}
