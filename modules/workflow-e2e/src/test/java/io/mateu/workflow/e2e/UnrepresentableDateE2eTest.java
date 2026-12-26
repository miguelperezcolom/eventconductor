package io.mateu.workflow.e2e;

import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.e2e.support.Definitions;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;

/** "A date that cannot be resolved at run time fails the timer (ERROR)": LocalDate.MAX, Java's own "no end date". */
class UnrepresentableDateE2eTest extends AbstractE2eTest {

    @Autowired WorkflowDefinitionRepository definitions;

    private void run(String key, String date) {
        Definitions.deploy(definitions, """
                id: %1$s-definition
                name: dates
                version: 1
                steps:
                  - { id: start, type: START, name: Start }
                  - { id: ask, type: ACTION, topic: t, name: Ask, preconditionStepId: start }
                  - { id: x, type: TIMER, name: X, preconditionStepId: ask, until: { date: "${endsOn}", offset: P1D } }
                  - { id: end, type: END, name: End, preconditionStepId: x }
                """.formatted(key));
        try {
            createProcess(key + "-definition", key, new Variable("endsOn", date));
        } catch (RuntimeException e) {
            // embedded, the engine's exception reaches the caller; what counts is how the process is left
        }
    }

    @Test
    void controlAnUnreadableDateFailsTheTimer() {
        run("dates-control", "whenever");
        assertThat(step("dates-control", "x").getStatus()).isEqualTo(StepExecutionStatus.ERROR);
    }

    @Test
    void aDateThatCannotBeResolvedFailsTheTimer() {
        run("dates-max", LocalDate.MAX.toString());
        assertThat(step("dates-max", "x").getStatus()).as("process " + process("dates-max").getStatus() + ", log " + errorsOf("dates-max"))
                .isEqualTo(StepExecutionStatus.ERROR);
    }
}
