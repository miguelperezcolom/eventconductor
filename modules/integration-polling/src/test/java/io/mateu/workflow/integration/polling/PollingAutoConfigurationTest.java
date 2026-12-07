package io.mateu.workflow.integration.polling;

import io.mateu.workflow.application.out.DownstreamEventPublisher;
import io.mateu.workflow.application.out.TriggerPauseRepository;
import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.application.services.InboundEventService;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import javax.sql.DataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class PollingAutoConfigurationTest {

    private ApplicationContextRunner runner() {
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(PollingAutoConfiguration.class))
                .withPropertyValues("workflow.schedulers.background=false")
                .withBean(WorkflowDefinitionRepository.class, () -> mock(WorkflowDefinitionRepository.class))
                .withBean(TriggerPauseRepository.class, () -> mock(TriggerPauseRepository.class))
                .withBean(InboundEventService.class, () -> mock(InboundEventService.class))
                .withBean(DownstreamEventPublisher.class, () -> (event, topic) -> { });
    }

    private static DataSource h2() {
        var dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:polling-auto-" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        return dataSource;
    }

    @Test
    void memoryUnlessTheEngineRunsOnJpaThenTheDatabase() {
        runner().run(context -> {
            assertThat(context).hasSingleBean(PollTriggers.class).hasSingleBean(PollTriggerHealth.class);
            assertThat(context.getBean(PollStateRepository.class)).isInstanceOf(InMemoryPollStateRepository.class);
        });
        runner().withBean(DataSource.class, PollingAutoConfigurationTest::h2)
                .run(context -> assertThat(context.getBean(PollStateRepository.class))
                        .isInstanceOf(InMemoryPollStateRepository.class));
        runner().withBean(DataSource.class, PollingAutoConfigurationTest::h2)
                .withPropertyValues("workflow.persistence=jpa")
                .run(context -> assertThat(context.getBean(PollStateRepository.class))
                        .isInstanceOf(JdbcPollStateRepository.class));
    }

    @Test
    void disabledLeavesPollingTriggersInert() {
        runner().withPropertyValues("workflow.poll.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(PollTriggers.class));
    }

    @Test
    void aScannedControllerWithPollingDisabledAnswers404InsteadOfFailingTheStart() {
        var api = new io.mateu.workflow.infra.config.MessageApiProperties();
        api.setAllowAnonymous(true);
        var none = new org.springframework.beans.factory.support.StaticListableBeanFactory().getBeanProvider(PollTriggers.class);
        var controller = new PollTriggerRestController(none, api);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> controller.list(null))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class)
                .hasMessageContaining("not enabled");
    }

    @Test
    void aServletAppGetsThePollingPageInTheIntegrationsMenu() {
        new org.springframework.boot.test.context.runner.WebApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(PollingAutoConfiguration.class))
                .withPropertyValues("workflow.schedulers.background=false")
                .withBean(WorkflowDefinitionRepository.class, () -> mock(WorkflowDefinitionRepository.class))
                .withBean(TriggerPauseRepository.class, () -> mock(TriggerPauseRepository.class))
                .withBean(InboundEventService.class, () -> mock(InboundEventService.class))
                .withBean(DownstreamEventPublisher.class, () -> (event, topic) -> { })
                .run(context -> {
                    org.assertj.core.api.Assertions.assertThat(context)
                            .hasSingleBean(io.mateu.workflow.integration.polling.console.PollingTriggers.class);
                    var entry = context.getBean(io.mateu.workflow.infra.in.ui.ConsoleMenuEntry.class);
                    org.assertj.core.api.Assertions.assertThat(entry.label()).isEqualTo("Polling");
                    org.assertj.core.api.Assertions.assertThat(entry.field()).isEqualTo("polling");
                    org.assertj.core.api.Assertions.assertThat(entry.holder().getDeclaredField(entry.field()).getType())
                            .isEqualTo(io.mateu.workflow.integration.polling.console.PollingTriggers.class);
                });
    }
}
