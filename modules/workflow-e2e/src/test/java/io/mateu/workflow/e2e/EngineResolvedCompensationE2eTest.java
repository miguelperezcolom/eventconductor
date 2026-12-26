package io.mateu.workflow.e2e;

import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.e2e.support.PublishedEvents;
import io.mateu.workflow.e2e.support.TestWorker;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * A step the engine itself starts (a compensation, its fallback, a retried on-timeout step) may be of a type the
 * engine also carries out (PUBLISH_EVENT, TRANSFORM, UNLOCK): it is carried out there too.
 */
class EngineResolvedCompensationE2eTest extends AbstractE2eTest {

    @Autowired PublishedEvents published;

    private void rolledBack(String definition, String key) {
        worker.on("pay", TestWorker.fail());
        createProcess(definition, key, new Variable("bookingId", "B-1"));
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertThat(process(key).getStatus())
                .as("undo is " + step(key, "undo").getStatus()).isEqualTo(ProcessStatus.COMPENSATED));
        assertThat(step(key, "undo").getStatus()).isEqualTo(StepExecutionStatus.COMPLETED);
    }

    @Test void controlAnActionCompensation() { rolledBack("comp-action", "case-01-a"); }

    @Test void controlASendMessageCompensation() { rolledBack("comp-message", "case-01-m"); }

    @Test void aPublishEventCompensation() {
        rolledBack("comp-publish", "case-01-p");
        assertThat(published.forProcess(process("case-01-p").getId())).hasSize(1);
    }

    @Test void aTransformCompensation() { rolledBack("comp-transform", "case-01-t"); }

    @Test void aPublishEventFallback() {
        worker.on("pay", TestWorker.fail());
        worker.on("undo", TestWorker.fail());
        createProcess("fallback-publish", "case-01-f", new Variable("bookingId", "B-1"));
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertThat(process("case-01-f").getStatus())
                .as("plan-b is " + step("case-01-f", "plan-b").getStatus()).isEqualTo(ProcessStatus.COMPENSATED));
    }

    @Test void aGroupUndoneByAnEvent() {
        worker.on("pay", TestWorker.fail());
        createProcess("group-publish", "case-01-g", new Variable("bookingId", "B-1"));
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertThat(process("case-01-g").getStatus())
                .isEqualTo(ProcessStatus.COMPLETED));
        assertThat(worker.invocationsOf("alternatives")).isEqualTo(1);
    }

    @Test void aRetriedOnTimeoutPublishEvent() {
        worker.on("ask", TestWorker.deferForever());
        worker.on("announce", TestWorker.failThenSucceed(1));
        createProcess("timeout-publish", "case-01-r", new Variable("bookingId", "B-1"));
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertThat(process("case-01-r").getStatus())
                .as("announce is " + step("case-01-r", "announce").getStatus() + ", dispatched "
                        + worker.invocationsOf("announce")).isEqualTo(ProcessStatus.COMPLETED));
    }
}
