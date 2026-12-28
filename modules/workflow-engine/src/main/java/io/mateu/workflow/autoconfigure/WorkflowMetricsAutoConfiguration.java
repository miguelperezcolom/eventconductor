package io.mateu.workflow.autoconfigure;

import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.application.out.WorkflowMetrics;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.infra.out.persistence.OutboxMessageEntityRepository;
import io.mateu.workflow.infra.out.persistence.OutboxMessageStatus;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

/**
 * Engine observability metrics, active when Micrometer is on the classpath and the host application
 * provides a {@code MeterRegistry} bean (typically via Spring Boot Actuator). Without a registry it
 * degrades to {@link WorkflowMetrics#NOOP}.
 *
 * <p>The MeterRegistry is looked up with {@link ObjectProvider} at bean-<em>creation</em> time rather
 * than gated with {@code @ConditionalOnBean} at condition-<em>evaluation</em> time. {@code
 * @ConditionalOnBean} only sees beans an earlier auto-configuration has already defined, so it needs
 * this class ordered after whichever one creates the registry — and that ordering was pinned by
 * class name to {@code org.springframework.boot.actuate.autoconfigure.metrics.*}, which Spring Boot 4
 * renamed to {@code org.springframework.boot.micrometer.metrics.autoconfigure.*}. The stale names
 * were silently ignored, the ordering was lost, the condition ran before the registry existed, and
 * every engine metric quietly vanished. Resolving the registry lazily removes the ordering
 * dependency entirely, so it cannot break again the next time Boot moves a package.
 */
@AutoConfiguration(before = WorkflowEngineAutoConfiguration.class)
@ConditionalOnClass(MeterRegistry.class)
public class WorkflowMetricsAutoConfiguration {

    /**
     * How long a count gauge may reuse its last value. {@code PT0S} restores a query per scrape.
     *
     * <p>Read off the {@link org.springframework.core.env.Environment} and parsed here rather than
     * injected with {@code @Value}: a placeholder on a {@code @Bean} parameter needs a
     * {@code PropertySourcesPlaceholderConfigurer} in the context, which a real application has and
     * a sliced test context does not — so the convenience would have made this auto-configuration
     * fail to load in exactly the harness that tests it. {@code DurationStyle} is what Boot's own
     * binder uses, so {@code 30s}, {@code PT30S} and {@code 2m} all work the same as anywhere else.
     */
    private static Duration gaugeTtl(org.springframework.core.env.Environment environment) {
        var configured = environment.getProperty("workflow.metrics.gauge-ttl");
        return configured == null || configured.isBlank()
                ? Duration.ofSeconds(30)
                : org.springframework.boot.convert.DurationStyle.detectAndParse(configured);
    }

    @Bean
    @ConditionalOnMissingBean(WorkflowMetrics.class)
    MicrometerWorkflowMetrics micrometerWorkflowMetrics(ObjectProvider<MeterRegistry> meterRegistry) {
        // The provider, not a resolved registry: MicrometerWorkflowMetrics resolves it on first use,
        // by when the registry exists. Resolving here would run too early and pin the no-op forever.
        return new MicrometerWorkflowMetrics(meterRegistry);
    }

    // Registered after all singletons exist so it does not depend on bean ordering:
    // the ProcessRepository implementation varies per persistence mode and may be
    // absent in applications that only embed the forms engine.
    @Bean
    SmartInitializingSingleton eventconductorRunningProcessesGauge(
            ObjectProvider<MeterRegistry> meterRegistry, ObjectProvider<ProcessRepository> processRepositories,
            org.springframework.core.env.Environment environment) {
        var gaugeTtl = gaugeTtl(environment);
        return () -> meterRegistry.ifAvailable(registry -> processRepositories.ifAvailable(repository -> {
            var cached = new CachedCount(() -> repository.countByStatus(ProcessStatus.RUNNING), gaugeTtl);
            Gauge.builder(MicrometerWorkflowMetrics.PROCESSES_RUNNING, cached, CachedCount::value)
                    .description("Workflow processes currently in RUNNING status. Sampled at most "
                            + "once per workflow.metrics.gauge-ttl, because counting them costs one "
                            + "index entry per running process on the engine's own database")
                    // The gauge holds its source weakly, and this one is referenced by nothing else.
                    .strongReference(true)
                    .register(registry);
        }));
    }

    /**
     * How many event triggers can fire, by origin — a definition's own {@code triggers} or an
     * {@code events.yaml} entry — so a dashboard shows a trigger that an import dropped, or that a
     * duplicate id silenced. Counting walks every definition, hence the same TTL as the other gauges.
     */
    @Bean
    SmartInitializingSingleton eventconductorEventTriggersGauge(
            ObjectProvider<MeterRegistry> meterRegistry,
            ObjectProvider<io.mateu.workflow.application.services.EventTriggerService> triggerServices,
            org.springframework.core.env.Environment environment) {
        var gaugeTtl = gaugeTtl(environment);
        return () -> meterRegistry.ifAvailable(registry -> triggerServices.ifAvailable(service -> {
            for (var origin : io.mateu.workflow.domain.aggregates.EventTriggerOrigin.values()) {
                var cached = new CachedCount(() -> service.count(origin), gaugeTtl);
                Gauge.builder(MicrometerWorkflowMetrics.EVENT_TRIGGERS, cached, CachedCount::value)
                        .tag("origin", origin.name().toLowerCase(java.util.Locale.ROOT))
                        .description("Event triggers that can start a process, by where they are declared"
                                + " (definition, events_file). Sampled at most once per workflow.metrics.gauge-ttl")
                        .strongReference(true)
                        .register(registry);
            }
        }));
    }

    /**
     * The pending-outbox gauge only makes sense with JPA persistence (in memory mode
     * events are dispatched synchronously and there is no outbox). Guarded on the
     * classpath because spring-data-jpa is an optional dependency of this module.
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "org.springframework.data.jpa.repository.JpaRepository")
    static class OutboxMetricsConfiguration {

        @Bean
        SmartInitializingSingleton eventconductorPendingOutboxGauge(
                ObjectProvider<MeterRegistry> meterRegistry,
                ObjectProvider<OutboxMessageEntityRepository> outboxRepositories,
                org.springframework.core.env.Environment environment) {
            var gaugeTtl = gaugeTtl(environment);
            return () -> meterRegistry.ifAvailable(registry -> outboxRepositories.ifAvailable(repository -> {
                var cached = new CachedCount(
                        () -> repository.countByStatus(OutboxMessageStatus.Pending.name()), gaugeTtl);
                Gauge.builder(MicrometerWorkflowMetrics.OUTBOX_PENDING, cached, CachedCount::value)
                        .description("Outbox messages waiting to be relayed. Sampled at most once per "
                                + "workflow.metrics.gauge-ttl: this count is cheapest when the outbox is "
                                + "drained and dearest when it is backed up, which is when the database "
                                + "can least afford to answer it once per pod per scrape")
                        .strongReference(true)
                        .register(registry);
                var status = OutboxMessageStatus.WaitingForKey.name();
                Gauge.builder(MicrometerWorkflowMetrics.OUTBOX_WAITING_FOR_KEY,
                                new CachedCount(() -> repository.countByStatus(status), gaugeTtl), CachedCount::value)
                        .description("Events that wait in the outbox table for an encryption key this engine does not have,"
                                + " with those behind them (Kafka mode). Sampled at most once per workflow.metrics.gauge-ttl")
                        .strongReference(true)
                        .register(registry);
                Gauge.builder(MicrometerWorkflowMetrics.OUTBOX_WAITING_FOR_KEY_AGE, new CachedCount(() ->
                                repository.findByStatusOrderByTimestamp(status, org.springframework.data.domain.PageRequest.of(0, 1)).stream()
                                        .mapToLong(row -> Math.max(0, java.time.Duration.between(row.getTimestamp(),
                                                java.time.LocalDateTime.now()).toSeconds())).findFirst().orElse(0), gaugeTtl), CachedCount::value)
                        .description("How long the oldest of them has waited; 0 with none")
                        .baseUnit("seconds")
                        .strongReference(true)
                        .register(registry);
            }));
        }
    }
}
