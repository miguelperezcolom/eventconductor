package io.mateu.workflow.autoconfigure;

import io.mateu.workflow.application.out.EmbeddedTaskExecutor;
import io.mateu.workflow.infra.out.async.UnservedTaskExecutor;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

/** An embedded engine always has an executor to hand tasks to, and never shadows the application's. */
class WorkflowEmbeddedTaskExecutorFallbackAutoConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(WorkflowEmbeddedTaskExecutorFallbackAutoConfiguration.class));

    @Test
    void withoutAnExecutorOfItsOwnTheApplicationGetsTheOneThatServesNothing() {
        runner.run(context -> assertThat(context).getBean(EmbeddedTaskExecutor.class)
                .isInstanceOf(UnservedTaskExecutor.class));
        runner.withPropertyValues("workflow.mode=embedded").run(context ->
                assertThat(context).getBean(EmbeddedTaskExecutor.class).isInstanceOf(UnservedTaskExecutor.class));
    }

    @Test
    void theApplicationsOwnExecutorWins() {
        EmbeddedTaskExecutor own = request -> { };
        runner.withBean("myWorker", EmbeddedTaskExecutor.class, () -> own).run(context -> {
            assertThat(context).hasSingleBean(EmbeddedTaskExecutor.class);
            assertThat(context.getBean(EmbeddedTaskExecutor.class)).isSameAs(own);
        });
    }

    @Test
    void kafkaModeHasNoEmbeddedExecutor() {
        runner.withPropertyValues("workflow.mode=kafka")
                .run(context -> assertThat(context).doesNotHaveBean(EmbeddedTaskExecutor.class));
    }
}
