package io.mateu.workflow.application.services;

import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import io.mateu.workflow.domain.aggregates.WorkflowDefinition;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The DSL side of a step's input / output: what import accepts, what it refuses, and the sensitive rules. */
class StepIoMappingDefinitionTest {

    private static final String DEFINITION = """
            id: booking
            name: Booking
            steps:
              - { id: start, type: START, name: Start }
              - id: charge
                type: ACTION
                name: Charge
                topic: work
                preconditionStepId: start
                input:
                  amount: "${booking.total}"
                  currency: EUR
                output:
                  chargeId: "id"
              - { id: end, type: END, name: End, preconditionStepId: charge }
            """;

    private static WorkflowDefinition definition(String yaml) {
        try {
            return new YAMLMapper().readValue(yaml, WorkflowDefinition.class);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void aStepWithMappingsIsAcceptedAndKeepsThem() {
        var definition = definition(DEFINITION);
        definition.checkInvariants();
        var charge = definition.steps().stream().filter(s -> "charge".equals(s.id())).findFirst().orElseThrow();
        assertThat(charge.input()).containsEntry("currency", "EUR");
        assertThat(charge.output()).containsEntry("chargeId", "id");
        assertThat(charge.mapsInput()).isTrue();
        assertThat(charge.mapsOutput()).isTrue();
    }

    @Test
    void aStepWithoutMappingsSerialisesAsBefore() throws Exception {
        var definition = definition(DEFINITION.replace("""
                    input:
                      amount: "${booking.total}"
                      currency: EUR
                    output:
                      chargeId: "id"
                """, ""));
        var json = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(definition.steps().get(1));
        assertThat(json).doesNotContain("\"input\"").doesNotContain("\"output\"");
    }

    @Test
    void malformedMappingsAreRefusedAtLoad() {
        assertThatThrownBy(definition(DEFINITION.replace("\"${booking.total}\"", "\"${booking.total +}\""))::checkInvariants)
                .hasMessageContaining("step 'charge' input").hasMessageContaining("is not a valid expression");
        assertThatThrownBy(definition(DEFINITION.replace("chargeId: \"id\"", "chargeId: \"id +\""))::checkInvariants)
                .hasMessageContaining("step 'charge' output.chargeId");
        assertThatThrownBy(definition(DEFINITION.replace("chargeId: \"id\"", "chargeId: \"${id}\""))::checkInvariants)
                .hasMessageContaining("is an expression, not a template");
        assertThatThrownBy(definition(DEFINITION.replace("topic: work", "topic: work\n    outputVariables: [x]"))::checkInvariants)
                .hasMessageContaining("output and outputVariables");
        assertThatThrownBy(definition(DEFINITION.replace("type: ACTION", "type: TIMER\n    duration: 1000"))::checkInvariants)
                .hasMessageContaining("input and output apply to ACTION, USER_TASK, RULE and PROCESS");
    }

    @Test
    void anInputRenamingASensitiveVariableIsRefused() {
        var refused = definition(DEFINITION.replace("steps:", "sensitiveVariables: [cardNumber]\nsteps:")
                .replace("currency: EUR", "currency: EUR\n      pan: \"${cardNumber}\""));
        assertThatThrownBy(refused::checkInvariants)
                .hasMessageContaining("input.pan reads the sensitive variable(s) cardNumber");
        var kept = definition(DEFINITION.replace("steps:", "sensitiveVariables: [cardNumber]\nsteps:")
                .replace("currency: EUR", "currency: EUR\n      cardNumber: \"${cardNumber}\""));
        kept.checkInvariants();
    }

    @Test
    void sensitiveOutputsProtectTheOutputKeys() {
        var definition = definition(DEFINITION.replace("output:", "sensitiveOutputs: true\n    output:"));
        definition.checkInvariants();
        assertThat(definition.sensitiveVariablePatterns()).containsExactly("chargeId");
    }
}
