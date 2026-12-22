package io.mateu.workflow.e2e;

import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.e2e.support.AbstractJpaE2eTest;
import io.mateu.workflow.e2e.support.TestWorker;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** A step's and a group's {@code retryPolicy} with the step executions in the database. */
class RetryPolicyJpaE2eTest extends AbstractJpaE2eTest {

    @Test
    void aStepRetriesAsItsPolicySays() {
        worker.on("fetch-rate", TestWorker.failThenSucceed(2));
        long started = System.nanoTime();

        createProcess("retry-policy", "retry-policy-jpa-1");

        await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                assertThat(process("retry-policy-jpa-1").getStatus()).isEqualTo(ProcessStatus.COMPLETED));
        assertThat(worker.invocationsOf("fetch-rate")).isEqualTo(3);
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isGreaterThanOrEqualTo(Duration.ofMillis(750));
    }

    @Test
    void aGroupsPolicyIsTheDefaultOfItsSteps() {
        worker.on("fetch-tax", TestWorker.fail());
        worker.on("fetch-fx", TestWorker.succeed());

        createProcess("retry-policy-group", "retry-policy-jpa-2");

        await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                assertThat(process("retry-policy-jpa-2").getStatus()).isEqualTo(ProcessStatus.ERROR));
        assertThat(worker.invocationsOf("fetch-tax")).isEqualTo(3);
    }
}
