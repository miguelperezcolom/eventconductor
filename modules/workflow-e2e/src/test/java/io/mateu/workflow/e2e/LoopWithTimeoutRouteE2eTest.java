package io.mateu.workflow.e2e;

import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.e2e.support.TestWorker;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** A loopBack runs "every step on a path from `to` to this step" again: an on-timeout route is such a path. */
class LoopWithTimeoutRouteE2eTest extends AbstractE2eTest {

    @Test void controlTheGuestAnswersInTheFirstPass() {
        worker.on("ask", TestWorker.succeed(TestWorker.var("answered", "yes")));
        createProcess("loop-reminder", "case-04-ctl");
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                assertThat(process("case-04-ctl").getStatus()).isEqualTo(ProcessStatus.COMPLETED));
    }

    @Test void eachPassWaitsForItsOwnTimeoutAndSendsItsOwnReminder() {
        // No answer to the first two questions; the third is answered.
        worker.on("ask", (req, cb, n) -> { if (n == 3) cb.complete(java.util.List.of(TestWorker.var("answered", "yes"))); });
        createProcess("loop-reminder", "case-04-two");
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> assertThat(process("case-04-two").getStatus())
                .isIn(ProcessStatus.COMPLETED, ProcessStatus.ERROR));
        assertThat(worker.invocationsOf("remind")).as("reminders sent; the process ended " + process("case-04-two").getStatus())
                .isEqualTo(2);
        assertThat(process("case-04-two").getStatus()).isEqualTo(ProcessStatus.COMPLETED);
    }
}
