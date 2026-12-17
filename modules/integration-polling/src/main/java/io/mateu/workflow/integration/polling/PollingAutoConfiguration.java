package io.mateu.workflow.integration.polling;

import io.mateu.workflow.application.out.DownstreamEventPublisher;
import io.mateu.workflow.application.out.TriggerPauseRepository;
import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.application.services.InboundEventService;
import io.mateu.workflow.infra.config.MessageApiProperties;
import io.mateu.workflow.infra.in.scheduler.SchedulerPass;
import io.mateu.workflow.schema.ManagedSchema;
import io.mateu.workflow.schema.ManagedSchemaInitializer;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;

/**
 * Polling triggers, wherever {@code integration-polling} is on the classpath beside the engine.
 * {@code workflow.poll.enabled=false} leaves them inert. State: the engine's database when it runs on jpa (its
 * own migrations and history table, {@code flyway_polling_history}), else memory — or as
 * {@code workflow.poll.persistence} says.
 */
@AutoConfiguration
@ConditionalOnProperty(name = "workflow.poll.enabled", havingValue = "true", matchIfMissing = true)
@ConditionalOnBean({WorkflowDefinitionRepository.class, InboundEventService.class, DownstreamEventPublisher.class})
@EnableConfigurationProperties(PollingProperties.class)
@Slf4j
public class PollingAutoConfiguration {

    static final String LOCATION = "classpath:db/migration/polling";
    static final String HISTORY_TABLE = "flyway_polling_history";

    @Bean
    @ConditionalOnMissingBean
    public PollStateRepository pollStateRepository(PollingProperties properties, ObjectProvider<DataSource> dataSources,
                                                   Environment environment,
                                                   org.springframework.beans.factory.BeanFactory beans) {
        var mode = properties.getPersistence() == null ? "auto" : properties.getPersistence();
        var dataSource = dataSources.getIfAvailable();
        var engineOnJpa = "jpa".equals(environment.getProperty("workflow.persistence"));
        var engineOnMongo = "mongo".equals(environment.getProperty("workflow.persistence"));
        if ("mongo".equals(mode) || ("auto".equals(mode) && engineOnMongo)) {
            return MongoStore.create(beans);
        }
        if ("memory".equals(mode) || ("auto".equals(mode) && (dataSource == null || !engineOnJpa))) {
            log.info("Polling triggers keep their state in memory: on restart each starts again with its 'initial'.");
            return new InMemoryPollStateRepository();
        }
        if (dataSource == null) {
            throw new IllegalStateException("workflow.poll.persistence=jdbc needs a data source.");
        }
        return new JdbcPollStateRepository(new JdbcTemplate(dataSource));
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean
    public PollTriggers pollTriggers(WorkflowDefinitionRepository definitions, TriggerPauseRepository pauses,
                                     InboundEventService inbound, DownstreamEventPublisher publisher,
                                     PollStateRepository states, PollingProperties properties,
                                     ObjectProvider<MeterRegistry> meters, Environment environment) {
        var polls = new PollTriggers(definitions, pauses, inbound, publisher, states, properties, meters);
        if (environment.getProperty(SchedulerPass.BACKGROUND_PROPERTY, Boolean.class, true)) {
            polls.start();
        }
        var registry = meters.getIfAvailable();
        if (registry != null) {
            io.micrometer.core.instrument.Gauge.builder("eventconductor.poll.incidents", polls,
                            p -> p.states().stream().filter(p::failing).count())
                    .description("Polling triggers failing beyond workflow.poll.failure-threshold")
                    .register(registry);
        }
        return polls;
    }

    @Bean
    @ConditionalOnMissingBean
    public PollTriggerHealth pollTriggerHealth(PollTriggers polls) {
        return new PollTriggerHealth(polls);
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    static class Web {

        @Bean
        @ConditionalOnBean(MessageApiProperties.class)
        @ConditionalOnMissingBean(PollTriggerRestController.class)
        PollTriggerRestController pollTriggerRestController(ObjectProvider<PollTriggers> polls,
                                                            MessageApiProperties apiProperties) {
            return new PollTriggerRestController(polls, apiProperties);
        }
    }

    /** The polling tables, applied by their own Flyway over their own history table, as the engine's are. */
    /** The Polling page of the console's Integrations menu. */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    @ConditionalOnClass(name = "io.mateu.core.infra.declarative.orchestrators.crud.Crud")
    static class Console {

        @Bean
        @org.springframework.context.annotation.Scope("prototype")
        @ConditionalOnMissingBean
        io.mateu.workflow.integration.polling.console.PollingTriggers pollingPage(PollTriggers polls) {
            return new io.mateu.workflow.integration.polling.console.PollingTriggers(polls);
        }

        @Bean
        io.mateu.workflow.infra.in.ui.ConsoleMenuEntry pollingMenuEntry() {
            return io.mateu.workflow.infra.in.ui.ConsoleMenuEntry.integration(40, "Polling",
                    io.mateu.workflow.integration.polling.console.PollingPages.class, "polling");
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "org.flywaydb.core.Flyway")
    static class Schema {

        @Bean
        @ConditionalOnProperty(prefix = "workflow.schema", name = "enabled", matchIfMissing = true)
        ManagedSchemaInitializer pollingSchemaInitializer(ObjectProvider<DataSource> dataSources) {
            return new ManagedSchemaInitializer(new ManagedSchema("polling", LOCATION, HISTORY_TABLE), dataSources);
        }
    }

    /** Kept apart so this class loads without the MongoDB driver on the classpath. */
    static final class MongoStore {

        static PollStateRepository create(org.springframework.beans.factory.BeanFactory beans) {
            if (!org.springframework.util.ClassUtils.isPresent("org.springframework.data.mongodb.core.MongoTemplate", null)) {
                throw new IllegalStateException("Polling state in MongoDB needs spring-boot-starter-data-mongodb.");
            }
            var mongo = beans.getBeanProvider(org.springframework.data.mongodb.core.MongoTemplate.class).getIfAvailable();
            if (mongo == null) {
                throw new IllegalStateException("Polling state in MongoDB needs a configured MongoDB (spring.mongodb.uri).");
            }
            return new MongoPollStateRepository(mongo);
        }
    }
}
