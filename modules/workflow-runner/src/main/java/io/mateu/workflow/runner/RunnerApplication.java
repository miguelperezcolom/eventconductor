package io.mateu.workflow.runner;

import io.mateu.workflow.autoconfigure.WorkflowEmbeddedApplication;
import io.mateu.workflow.test.WorkflowTestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

/**
 * What a run boots: the engine embedded, in memory, with the test kit's clock, stubbing worker and runtime — the
 * same engine an {@code @EventConductorTest} gets — and the {@link RunObserver} that reports every step.
 */
@WorkflowEmbeddedApplication
@Import(WorkflowTestConfiguration.class)
class RunnerApplication {

    /** Static: a post-processor is instantiated before the configuration it is declared in. */
    @Bean
    static RunObserver workflowRunObserver() {
        return new RunObserver();
    }
}
