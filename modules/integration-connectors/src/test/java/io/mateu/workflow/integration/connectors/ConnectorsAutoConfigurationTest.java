package io.mateu.workflow.integration.connectors;

import io.mateu.workflow.application.out.WorkflowDefinitionExpander;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

class ConnectorsAutoConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(ConnectorsAutoConfiguration.class));

    @Test
    void loadsTheClasspathConnectorsAndContributesTheExpander() {
        runner.run(context -> {
            assertThat(context).hasSingleBean(WorkflowDefinitionExpander.class).hasSingleBean(ConnectorMcpTools.class);
            assertThat(context.getBean(ConnectorRegistry.class).findAll()).extracting(Connector::ref)
                    .containsExactly("github@1", "slack@1");
        });
    }

    @Test
    void itCanBeSwitchedOff() {
        runner.withPropertyValues("workflow.connectors.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(ConnectorRegistry.class)
                        .doesNotHaveBean(WorkflowDefinitionExpander.class));
    }
}
