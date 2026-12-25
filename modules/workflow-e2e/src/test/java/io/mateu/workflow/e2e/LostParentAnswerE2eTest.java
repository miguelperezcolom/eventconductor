package io.mateu.workflow.e2e;

import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.dtos.events.domain.StepExecutionStatusChanged;
import io.mateu.workflow.dtos.events.integration.TaskStatus;
import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.e2e.support.LostParentAnswer;
import io.mateu.workflow.e2e.support.TestWorker;
import io.mateu.workflow.infra.in.async.processdomainevent.ProcessDomainEventCommand;
import io.mateu.workflow.infra.in.async.processdomainevent.ProcessDomainEventUseCase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link LostParentAnswerJpaE2eTest} on a store without transactions (memory here, as MongoDB): there a child that
 * completed is stored on its own too, so its parent is lost the same way.
 */
@Import(LostParentAnswer.class)
class LostParentAnswerE2eTest extends AbstractE2eTest {

    @Autowired ProcessDomainEventUseCase processDomainEventUseCase;

    @AfterEach
    void databaseBack() {
        LostParentAnswer.disarm();
    }

    @Test
    void aParentWhoseChildCompletedIsToldOnRedelivery() {
        worker.on("child-work", (request, callback, n) -> {
            // From here on, only the end of the child reads the parent's step.
            LostParentAnswer.armRead("spawn-child");
            callback.complete();
        });
        try {
            createProcess("parent-flow", "lost-answer");
        } catch (RuntimeException expected) {
            // the database went away
        }
        assertThat(LostParentAnswer.failures()).isEqualTo(1);
        var childKey = "parent:" + step("lost-answer", "spawn-child").getId();
        assertThat(process(childKey).getStatus()).isEqualTo(ProcessStatus.COMPLETED);
        assertThat(process("lost-answer").getStatus()).isEqualTo(ProcessStatus.RUNNING);

        var work = step(childKey, "child-work");
        for (int i = 0; i < 2; i++) { // at least once: the second finds the parent told
            processDomainEventUseCase.handle(new ProcessDomainEventCommand(new StepExecutionStatusChanged(
                    work.getId(), TaskStatus.COMPLETED, List.of(), work.getProcessId())));
        }

        assertThat(process("lost-answer").getStatus()).isEqualTo(ProcessStatus.COMPLETED);
        assertThat(worker.invocationsOf("child-work")).isEqualTo(1);
    }
}
