package io.mateu.workflow.e2e;

import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.e2e.support.TestWorker;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * A step's {@code retryPolicy}, and a group's as the default of its steps. The engine's own backoff in this suite
 * is a fixed 50 ms, so a wait the policy sets is told apart by how long the retries take.
 */
class RetryPolicyE2eTest extends AbstractE2eTest {

    @Test
    void aStepRetriesAsItsPolicySays() {
        worker.on("fetch-rate", TestWorker.failThenSucceed(2));
        long started = System.nanoTime();

        createProcess("retry-policy", "retry-policy-1");

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(process("retry-policy-1").getStatus()).isEqualTo(ProcessStatus.COMPLETED));
        assertThat(worker.invocationsOf("fetch-rate")).isEqualTo(3);
        // Two waits of 400 ms (multiplier 1), not the engine's 50 ms.
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isGreaterThanOrEqualTo(Duration.ofMillis(750));
    }

    @Test
    void aStepRunsOutOfItsPolicysRetries() {
        worker.on("fetch-rate", TestWorker.fail());

        createProcess("retry-policy", "retry-policy-2");

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(process("retry-policy-2").getStatus()).isEqualTo(ProcessStatus.ERROR));
        assertThat(worker.invocationsOf("fetch-rate")).isEqualTo(4);
    }

    @Test
    void aGroupsPolicyIsTheDefaultOfItsSteps() {
        worker.on("fetch-tax", TestWorker.fail());
        worker.on("fetch-fx", TestWorker.failThenSucceed(1));

        createProcess("retry-policy-group", "retry-policy-3");

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(process("retry-policy-3").getStatus()).isEqualTo(ProcessStatus.ERROR));
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            assertThat(worker.invocationsOf("fetch-tax")).as("the group's 2 retries").isEqualTo(3);
            // Its own retries: 1 — enough for one failure; it completes on the second attempt.
            assertThat(worker.invocationsOf("fetch-fx")).isEqualTo(2);
        });
    }
}
