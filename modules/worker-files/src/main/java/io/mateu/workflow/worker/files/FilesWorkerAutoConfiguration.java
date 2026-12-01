package io.mateu.workflow.worker.files;

import io.mateu.workflow.worker.api.TaskRegistration;
import io.mateu.workflow.worker.sql.NamedDataSources;
import io.mateu.workflow.worker.sql.SqlWorkerProperties;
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
import org.springframework.core.env.Environment;

import javax.sql.DataSource;
import java.util.Map;

/**
 * Serves each job under {@code workflow.files.jobs} as task {@code files-<name>@1}: one
 * {@link TaskRegistration} bean per job, collected by the worker transport on the classpath. Datasources
 * are worker-sql's ({@code workflow.sql.datasources}, plus the application's own as {@code default}).
 * No jobs → nothing registered; {@code workflow.files.enabled=false} leaves the module out.
 */
@AutoConfiguration(afterName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
@ConditionalOnProperty(name = "workflow.files.enabled", havingValue = "true", matchIfMissing = true)
@EnableConfigurationProperties({FilesWorkerProperties.class, SqlWorkerProperties.class})
public class FilesWorkerAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public FileJobs fileJobs(FilesWorkerProperties properties, SqlWorkerProperties sql,
                             ObjectProvider<DataSource> dataSource,
                             ObjectProvider<io.micrometer.core.instrument.MeterRegistry> registry) {
        return new FileJobs(properties, new NamedDataSources(sql.getDatasources(), dataSource::getIfAvailable),
                metricsFor(registry));
    }

    /** One task registration per configured job, named {@code fileJob.<name>}. */
    @Bean
    public static BeanDefinitionRegistryPostProcessor fileJobTaskRegistrations(Environment environment) {
        return registry -> {
            var jobs = Binder.get(environment)
                    .bind("workflow.files.jobs", Bindable.mapOf(String.class, Object.class))
                    .orElse(Map.of());
            var factory = (BeanFactory) registry;
            for (var name : jobs.keySet()) {
                ((BeanDefinitionRegistry) registry).registerBeanDefinition("fileJob." + name,
                        new RootBeanDefinition(TaskRegistration.class,
                                () -> factory.getBean(FileJobs.class).registration(name)));
            }
        };
    }

    private static FileJobs.Metrics metricsFor(ObjectProvider<io.micrometer.core.instrument.MeterRegistry> registry) {
        return (job, outcome, nanos) -> {
            var meters = registry.getIfAvailable();
            if (meters == null) return;
            io.micrometer.core.instrument.Timer.builder("eventconductor.file.jobs")
                    .description("File jobs (import, extract, transfer) run as tasks, by job and outcome")
                    .tag("job", job)
                    .tag("outcome", outcome)
                    .register(meters)
                    .record(java.time.Duration.ofNanos(nanos));
        };
    }
}
