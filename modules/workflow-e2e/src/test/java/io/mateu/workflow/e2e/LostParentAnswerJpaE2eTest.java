package io.mateu.workflow.e2e;

import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.e2e.support.AbstractJpaE2eTest;
import io.mateu.workflow.e2e.support.LostParentAnswer;
import io.mateu.workflow.e2e.support.TestWorker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A child process is stored as ended and its parent step is told next. The database goes away in between: the relay
 * delivers the event again, the child's status does not change this time, and the parent has to be told all the same.
 * It was not, and stayed RUNNING for good. Found by the chaos nightly (embedded-mongo, seed 47411, #983).
 */
@Import(LostParentAnswer.class)
class LostParentAnswerJpaE2eTest extends AbstractJpaE2eTest {

    @AfterEach
    void databaseBack() {
        LostParentAnswer.disarm();
    }

    @Test
    void aParentWhoseChildCompletedIsToldOnRedelivery() {
        worker.on("child-work", TestWorker.succeed());
        LostParentAnswer.arm("spawn-child", StepExecutionStatus.COMPLETED);

        createProcess("parent-flow", "lost-answer-completed");

        awaitStatus("lost-answer-completed", ProcessStatus.COMPLETED);
        assertThat(LostParentAnswer.failures()).isEqualTo(1);
        assertThat(worker.invocationsOf("child-work")).isEqualTo(1);
    }

    @Test
    void aParentWhoseChildFailedIsToldOnRedelivery() {
        worker.on("child-work", TestWorker.fail());
        LostParentAnswer.arm("spawn-child", StepExecutionStatus.ERROR);

        createProcess("parent-flow", "lost-answer-failed");

        awaitStatus("lost-answer-failed", ProcessStatus.ERROR);
        assertThat(LostParentAnswer.failures()).isEqualTo(1);
        assertThat(worker.invocationsOf("child-work")).isEqualTo(1);
    }
}
