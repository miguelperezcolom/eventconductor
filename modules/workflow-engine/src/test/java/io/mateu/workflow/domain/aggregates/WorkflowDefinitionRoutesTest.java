package io.mateu.workflow.domain.aggregates;

import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The steps a step names as a route the engine takes for it — its on-timeout branch and its compensation — as
 * the engine checks a definition. A timeout with an on-timeout branch is handled, so a branch that cannot run
 * (misspelled, the step itself, one that already ran) swallowed the timeout: the process ended COMPLETED with
 * its business path cancelled.
 */
class WorkflowDefinitionRoutesTest {

    private static final YAMLMapper YAML = new YAMLMapper();

    private static final String VALID = """
            id: charge
            name: Charge with a deadline
            steps:
              - { id: start, type: START, name: Start }
              - { id: quote, type: ACTION, name: Quote, topic: t, preconditionStepId: start }
              - { id: charge, type: ACTION, name: Charge, topic: t, timeout: 60, onTimeoutStepId: cancel-booking,
                  preconditionStepId: quote, compensable: true, compensationStepId: refund }
              - { id: ship, type: ACTION, name: Ship, topic: t, preconditionStepId: charge }
              - { id: done, type: END, name: Done, preconditionStepId: ship }
              - { id: cancel-booking, type: ACTION, name: Cancel, topic: t,
                  preconditions: [ { stepId: charge, expression: "false" } ] }
              - { id: refund, type: ACTION, name: Refund, topic: t }
            """;

    /** Without the compensation step, which nothing would start once the charge names another. */
    private static String withoutRefund() {
        return VALID.replace("  - { id: refund, type: ACTION, name: Refund, topic: t }\n", "");
    }

    private static WorkflowDefinition parse(String yaml) throws Exception {
        return YAML.readValue(yaml, WorkflowDefinition.class);
    }

    @Test
    void anOnTimeoutBranchAfterItsStepPasses() throws Exception {
        assertThatNoException().isThrownBy(parse(VALID)::checkInvariants);
        assertThatNoException().isThrownBy(parse(VALID.replace("onTimeoutStepId: cancel-booking", "onTimeoutStepId: done"))::checkInvariants);
    }

    /**
     * The engine starts an on-timeout branch when its step times out, whatever the branch's own preconditions
     * say — so it needs none, as a compensation needs none. A link under a permanently false guard, which is
     * how one had to be written, still works.
     */
    @Test
    void anOnTimeoutBranchNeedsNoPreconditionOfItsOwn() throws Exception {
        var unanchored = VALID.replace("""
                  - { id: cancel-booking, type: ACTION, name: Cancel, topic: t,
                      preconditions: [ { stepId: charge, expression: "false" } ] }
                """, "  - { id: cancel-booking, type: ACTION, name: Cancel, topic: t }\n");
        assertThat(unanchored).isNotEqualTo(VALID);
        assertThatNoException().isThrownBy(parse(unanchored)::checkInvariants);

        var escalated = parse("""
                id: approval
                name: Approval
                steps:
                  - { id: start, type: START, name: Start }
                  - { id: approve, type: USER_TASK, name: Approve, formId: f, preconditionStepId: start,
                      escalation: [ { after: PT1M, action: escalateTo, escalateTo: manager } ] }
                  - { id: manager, type: USER_TASK, name: Manager, formId: f }
                """);
        assertThatNoException().isThrownBy(escalated::checkInvariants);
    }

    @Test
    void aMisspelledOnTimeoutStepIdIsRefused() throws Exception {
        var definition = parse(VALID.replace("onTimeoutStepId: cancel-booking", "onTimeoutStepId: cancel-bookng"));
        assertThatThrownBy(definition::checkInvariants).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Step 'charge' references unknown on-timeout step 'cancel-bookng'");
    }

    @Test
    void aStepThatTimesOutToItselfIsRefused() throws Exception {
        var definition = parse(VALID.replace("onTimeoutStepId: cancel-booking", "onTimeoutStepId: charge"));
        assertThatThrownBy(definition::checkInvariants).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Step 'charge' cannot have itself as its on-timeout step");
    }

    @Test
    void anOnTimeoutBranchThatHasAlreadyRunIsRefused() throws Exception {
        assertThatThrownBy(parse(VALID.replace("onTimeoutStepId: cancel-booking", "onTimeoutStepId: start"))::checkInvariants)
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("is step 'start', the START");
        assertThatThrownBy(parse(VALID.replace("onTimeoutStepId: cancel-booking", "onTimeoutStepId: quote"))::checkInvariants)
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("is step 'quote', which 'charge' waits for");
    }

    @Test
    void anEscalationToTheStartIsRefused() throws Exception {
        var definition = parse("""
                id: approval
                name: Approval
                steps:
                  - { id: start, type: START, name: Start }
                  - { id: approve, type: USER_TASK, name: Approve, formId: f, preconditionStepId: start,
                      escalation: [ { after: PT1M, action: escalateTo, escalateTo: start } ] }
                  - { id: done, type: END, name: Done, preconditionStepId: approve }
                """);
        assertThatThrownBy(definition::checkInvariants).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("escalateTo is step 'start', the START");
    }

    @Test
    void aCompensationThatIsTheStartOrAnEndIsRefused() throws Exception {
        assertThatThrownBy(parse(withoutRefund().replace("compensationStepId: refund", "compensationStepId: done"))::checkInvariants)
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("compensationStepId is step 'done', a END");
        assertThatThrownBy(parse(withoutRefund().replace("compensationStepId: refund", "compensationStepId: start"))::checkInvariants)
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("compensationStepId is step 'start', a START");
    }

    @Test
    void theStepsOfAnInlineBodyAreHeldToTheSameRules() throws Exception {
        var definition = parse("""
                id: parent
                name: Parent
                steps:
                  - { id: start, type: START, name: Start }
                  - id: body
                    type: PROCESS
                    name: Body
                    preconditionStepId: start
                    steps:
                      - { id: in, type: START, name: In }
                      - { id: work, type: ACTION, name: Work, topic: t, timeout: 60, onTimeoutStepId: nowhere, preconditionStepId: in }
                """);
        assertThatThrownBy(definition::checkInvariants).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("parent.body").hasMessageContaining("unknown on-timeout step 'nowhere'");
    }
}
