package io.mateu.workflow.e2e.support;

import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.application.services.ProcessOperationsService;
import io.mateu.workflow.domain.aggregates.Process;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.security.AuthorizationContext;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * A node stopped while an embedded worker is half way through a task, with no worker pool: it waits for the task,
 * whose answer is stored, so the next node does not run it again.
 */
public abstract class StopScenario {

    private static final AuthorizationContext ANN = new AuthorizationContext("ann", List.of(), List.of());

    protected abstract ConfigurableApplicationContext up(String... properties);

    /** Starts the process whose second step is run by a thread of the engine's own. */
    protected void start(ConfigurableApplicationContext node, String key) {
        node.getBean(ProcessOperationsService.class).start("timer", key, List.of(), ANN, null);
    }

    protected abstract String stepAfterTheWait();

    @Test
    void aTaskInHandWhenTheNodeStopsIsNotRunAgain() throws Exception {
        var begun = new CountDownLatch(1);
        var ended = new CountDownLatch(1);
        var first = up();
        first.getBean(TestWorker.class).on(stepAfterTheWait(), (request, callback, invocation) -> {
            begun.countDown();
            try {
                Thread.sleep(2_000);
            } catch (InterruptedException e) {
                return; // abandoned: no answer
            }
            callback.complete();
            ended.countDown();
        });
        start(first, "stopped");
        assertThat(begun.await(20, TimeUnit.SECONDS)).isTrue();
        first.close();
        assertThat(ended.getCount()).as("the task was left half way").isZero();

        try (var second = up()) {
            await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> assertThat(second.getBean(ProcessRepository.class)
                    .findByBusinessKey("stopped").map(Process::getStatus)).contains(ProcessStatus.COMPLETED));
            assertThat(second.getBean(TestWorker.class).invocationsOf(stepAfterTheWait())).isZero();
        }
    }

    @Test
    void aTaskThatOutlastsTheGraceDoesNotHoldTheShutdown() throws Exception {
        var begun = new CountDownLatch(1);
        var node = up("--workflow.embedded.worker-shutdown-grace-ms=500");
        node.getBean(TestWorker.class).on(stepAfterTheWait(), (request, callback, invocation) -> {
            begun.countDown();
            try {
                Thread.sleep(20_000);
            } catch (InterruptedException e) {
                // the shutdown gave up on it
            }
        });
        start(node, "endless");
        assertThat(begun.await(20, TimeUnit.SECONDS)).isTrue();
        assertThat(closing(node)).isLessThan(Duration.ofSeconds(8));
    }

    @Test
    void aNodeWithNothingInHandDoesNotWait() {
        assertThat(closing(up())).isLessThan(Duration.ofSeconds(5));
    }

    private static Duration closing(ConfigurableApplicationContext node) {
        var before = System.nanoTime();
        node.close();
        return Duration.ofNanos(System.nanoTime() - before);
    }
}
