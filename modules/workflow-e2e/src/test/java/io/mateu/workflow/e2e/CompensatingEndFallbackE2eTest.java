package io.mateu.workflow.e2e;

import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.e2e.support.TestWorker;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** A compensation's onErrorStepId runs when it fails, also in the rollback an END with compensate: true starts. */
class CompensatingEndFallbackE2eTest extends AbstractE2eTest {

    private void ends(String key) {
        createProcess("end-fallback", key);
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(process(key).getStatus())
                .isIn(ProcessStatus.COMPENSATED, ProcessStatus.COMPENSATION_FAILED));
    }

    @Test void controlTheCancellationWorks() {
        ends("case-07-ctl");
        assertThat(process("case-07-ctl").getStatus()).isEqualTo(ProcessStatus.COMPENSATED);
    }

    @Test void theFallbackRunsWhenTheCancellationFails() {
        worker.on("cancel-room", TestWorker.fail());
        ends("case-07");
        assertThat(worker.invocationsOf("cancel-by-hand")).as("fallback runs; the process ended " + process("case-07").getStatus()).isEqualTo(1);
        assertThat(process("case-07").getStatus()).isEqualTo(ProcessStatus.COMPENSATED);
    }
}
