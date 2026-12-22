package io.mateu.workflow.e2e;

import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.e2e.support.TestWorker;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * A compensation step with {@code retries}: its retries run like any step's. Found by the pre-2.53 chaos campaign.
 * Once a compensation was given a retry, a saga whose refund failed ended in ERROR, not COMPENSATION_FAILED. One
 * whose refund failed once and then worked never finished. The retry was scheduled, released back to CREATED, and
 * never dispatched again. A compensation has no preconditions of its own: the rollback starts it, and the
 * step-over that follows a retry only dispatches steps whose preconditions hold.
 */
class CompensationRetriesE2eTest extends AbstractE2eTest {

    @Test
    void aCompensationThatFailsOnceIsRetriedAndTheSagaIsCompensated() {
        worker.on("charge", TestWorker.succeed());
        worker.on("ship", TestWorker.fail());
        worker.on("refund", TestWorker.failThenSucceed(1));

        createProcess("compensation-retrying", "cr-1");

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(process("cr-1").getStatus()).isEqualTo(ProcessStatus.COMPENSATED));
        assertThat(worker.invocationsOf("refund")).isEqualTo(2);
        assertThat(step("cr-1", "refund").getStatus()).isEqualTo(StepExecutionStatus.COMPLETED);
    }

    @Test
    void aCompensationThatFailsEveryRetryEndsTheSagaInCompensationFailed() {
        worker.on("charge", TestWorker.succeed());
        worker.on("ship", TestWorker.fail());
        worker.on("refund", TestWorker.fail());

        createProcess("compensation-retrying", "cr-2");

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(process("cr-2").getStatus()).isEqualTo(ProcessStatus.COMPENSATION_FAILED));
        assertThat(worker.invocationsOf("refund")).as("1 attempt + 2 retries").isEqualTo(3);
    }
}
