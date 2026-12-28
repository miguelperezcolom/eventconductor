package io.mateu.workflow.domain.aggregates;

import io.mateu.workflow.dtos.events.integration.TaskStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/** A step's status is announced in the statuses of a task, which are fewer. */
class StepExecutionAnnouncedStatusTest {

    @ParameterizedTest
    @EnumSource(StepExecutionStatus.class)
    void aStepInAnyStatusCanBeAnnounced(StepExecutionStatus status) {
        var step = StepExecution.builder().id("s").processId("p").stepId("s").status(status).build();
        assertThatCode(step::announceStatusAgain).doesNotThrowAnyException();
    }

    /** Waiting for its retry, or for a lock, it is a step that has not ended. */
    @Test
    void whatIsNoTasksStatusIsAnnouncedAsPending() {
        for (var status : StepExecutionStatus.values()) {
            var announced = StepExecution.announced(status);
            assertThat(announced.name()).isEqualTo(status == StepExecutionStatus.AWAITING_RETRY
                    || status == StepExecutionStatus.WAITING_ON_LOCK ? TaskStatus.PENDING.name() : status.name());
        }
    }
}
