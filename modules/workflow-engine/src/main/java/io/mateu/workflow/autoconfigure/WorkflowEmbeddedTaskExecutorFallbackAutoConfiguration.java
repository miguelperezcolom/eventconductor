package io.mateu.workflow.autoconfigure;

import io.mateu.workflow.application.out.EmbeddedTaskExecutor;
import io.mateu.workflow.infra.out.async.UnservedTaskExecutor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;

/**
 * An {@link EmbeddedTaskExecutor} for an embedded engine whose application declares none
 * ({@link UnservedTaskExecutor}), so that the engine starts without a worker and a task that does
 * get dispatched waits with a message saying how to serve it.
 *
 * <p>An auto-configuration rather than a scanned bean so that {@code @ConditionalOnMissingBean} sees
 * every bean the application and the other modules define: the application's own executor, and the
 * one {@code worker-embedded} registers for its {@code TaskHandler}s — after which this one is ordered.
 */
@AutoConfiguration(afterName = "io.mateu.workflow.worker.embedded.WorkerEmbeddedAutoConfiguration")
@ConditionalOnProperty(name = "workflow.mode", havingValue = "embedded", matchIfMissing = true)
@Slf4j
public class WorkflowEmbeddedTaskExecutorFallbackAutoConfiguration {

    @Bean("eventconductorUnservedTaskExecutor")
    @ConditionalOnMissingBean(EmbeddedTaskExecutor.class)
    EmbeddedTaskExecutor unservedTaskExecutor() {
        log.info("No EmbeddedTaskExecutor bean: workflows without tasks run as usual; an ACTION step stays"
                + " PENDING until a worker serves it (declare an EmbeddedTaskExecutor bean, add worker-embedded,"
                + " or use HTTP workers)");
        return new UnservedTaskExecutor();
    }
}
