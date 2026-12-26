package io.mateu.workflow.e2e;

import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.e2e.support.Definitions;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The guard the documentation uses everywhere, "amount > 1000" (workflow-definitions, retries-timeouts-compensation,
 * step-types), with an amount that has cents; and what a guard that cannot be evaluated leaves in the log.
 */
class DecimalGuardE2eTest extends AbstractE2eTest {

    @Autowired WorkflowDefinitionRepository definitions;

    /** An approval that only orders above 1000 need, then the payment. */
    private void approvalByStepGuard(String id, String key, String amount) {
        Definitions.deploy(definitions, """
                id: %s
                name: approval
                version: 1
                steps:
                  - { id: start, type: START, name: Start }
                  - { id: approve, type: ACTION, topic: approvals, name: Approve, preconditionStepId: start, preconditionExpression: "amount > 1000" }
                  - { id: pay, type: ACTION, topic: payments, name: Pay, preconditionStepId: approve }
                  - { id: end, type: END, name: End, preconditionStepId: pay }
                """.formatted(id));
        createProcess(id, key, new Variable("amount", amount));
    }

    @Test
    void controlAWholeAmountAbove1000IsApproved() {
        approvalByStepGuard("guard-a", "guard-control", "1200");
        assertThat(process("guard-control").getStatus()).isEqualTo(ProcessStatus.COMPLETED);
        assertThat(step("guard-control", "approve").getStatus()).isEqualTo(StepExecutionStatus.COMPLETED);
    }

    @Test
    void anAmountWithCentsAbove1000IsApproved() {
        approvalByStepGuard("guard-b", "guard-cents", "1200.50");
        assertThat(step("guard-cents", "approve").getStatus())
                .as("approval of 1200.50 under 'amount > 1000'; process " + process("guard-cents").getStatus() + ", pay "
                        + step("guard-cents", "pay").getStatus() + ", log " + errorsOf("guard-cents"))
                .isEqualTo(StepExecutionStatus.COMPLETED);
    }

    private void choice(String id, String key, String amount) {
        Definitions.deploy(definitions, """
                id: %s
                name: choice
                version: 1
                steps:
                  - { id: start, type: START, name: Start }
                  - { id: big, type: ACTION, topic: t, name: Big, preconditions: [ { stepId: start, expression: "amount > 1000" } ] }
                  - { id: small, type: ACTION, topic: t, name: Small, preconditions: [ { stepId: start, expression: "amount <= 1000" } ] }
                  - { id: end, type: END, name: End, joinType: ANY, preconditionStepIds: [big, small] }
                """.formatted(id));
        createProcess(id, key, new Variable("amount", amount));
    }

    @Test
    void controlATwoWayChoiceOnAWholeAmountFinishes() {
        choice("guard-c", "guard-choice-control", "99");
        assertThat(process("guard-choice-control").getStatus()).isEqualTo(ProcessStatus.COMPLETED);
    }

    @Test
    void aTwoWayChoiceOnAnAmountWithCentsTakesOneWay() {
        choice("guard-d", "guard-choice", "99.95");
        assertThat(process("guard-choice").getStatus()).as("big " + step("guard-choice", "big").getStatus() + ", small "
                + step("guard-choice", "small").getStatus() + ", log " + errorsOf("guard-choice")).isEqualTo(ProcessStatus.COMPLETED);
    }

    /** The same comparison in a TRANSFORM. */
    @Test
    void aTransformComparesAnAmountWithCents() {
        Definitions.deploy(definitions, """
                id: guard-e
                name: transform
                version: 1
                steps:
                  - { id: start, type: START, name: Start }
                  - { id: x, type: TRANSFORM, name: X, preconditionStepId: start, set: { priority: "${amount > 1000 ? 90 : 40}" } }
                  - { id: end, type: END, name: End, preconditionStepId: x }
                """);
        createProcess("guard-e", "guard-transform", new Variable("amount", "1200.50"));
        assertThat(process("guard-transform").getStatus()).as(errorsOf("guard-transform").toString()).isEqualTo(ProcessStatus.COMPLETED);
        assertThat(Definitions.variable(process("guard-transform"), "priority")).isEqualTo("90");
    }

    private long unreadableGuards(String key, String step) {
        return logsOf(key).stream().filter(line -> line.contains("of step " + step) && line.contains("could not be evaluated")).count();
    }

    /** It counts as false, as ever; and the process's log says so, once however many times it is evaluated. */
    @Test
    void aGuardThatCannotBeEvaluatedIsToldOnceInTheProcessLog() {
        Definitions.deploy(definitions, """
                id: guard-unreadable
                name: unreadable
                version: 1
                steps:
                  - { id: start, type: START, name: Start }
                  - { id: a, type: ACTION, topic: t, name: A, preconditionStepId: start }
                  - { id: b, type: ACTION, topic: t, name: B, preconditionStepId: a }
                  - { id: guarded, type: ACTION, topic: t, name: Guarded, preconditionStepId: start, preconditionExpression: "amount > 1000" }
                  - { id: linked, type: ACTION, topic: t, name: Linked, preconditions: [ { stepId: start, expression: "amount > 1000" } ] }
                  - { id: end, type: END, name: End, preconditionStepId: b }
                """);
        createProcess("guard-unreadable", "guard-unreadable", new Variable("amount", "a lot"));
        assertThat(step("guard-unreadable", "guarded").getStatus()).isNotEqualTo(StepExecutionStatus.COMPLETED);
        assertThat(step("guard-unreadable", "linked").getStatus()).isNotEqualTo(StepExecutionStatus.COMPLETED);
        assertThat(unreadableGuards("guard-unreadable", "guarded")).as(logsOf("guard-unreadable").toString()).isEqualTo(1);
        assertThat(unreadableGuards("guard-unreadable", "linked")).isEqualTo(1);
    }

    @Test
    void aGuardThatIsFalseSaysNothing() {
        approvalByStepGuard("guard-false", "guard-false", "99.95");
        assertThat(unreadableGuards("guard-false", "approve")).isZero();
    }
}
