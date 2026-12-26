package io.mateu.workflow.e2e;

import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.e2e.support.Definitions;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The function library in a TRANSFORM and in a step's input (guides/transforming-data): jsonParse(text) and
 * json:parse on the case they exist for, a variable holding JSON; and dates that are epoch milliseconds.
 */
class JsonFunctionsE2eTest extends AbstractE2eTest {

    @Autowired WorkflowDefinitionRepository definitions;

    private String transformed(String key, String expression, Variable... variables) {
        Definitions.deploy(definitions, """
                id: %1$s-definition
                name: transform
                version: 1
                steps:
                  - { id: start, type: START, name: Start }
                  - { id: x, type: TRANSFORM, name: X, preconditionStepId: start, set: { out: "${%2$s}" } }
                  - { id: end, type: END, name: End, preconditionStepId: x }
                """.formatted(key, expression));
        createProcess(key + "-definition", key, variables);
        assertThat(process(key).getStatus()).as(expression + ": " + errorsOf(key)).isEqualTo(ProcessStatus.COMPLETED);
        return Definitions.variable(process(key), "out");
    }

    private static final Variable BOOKING = new Variable("booking", "{\"guest\":\"Ada\",\"nights\":3}");

    @Test
    void controlOtherFunctionsReadTheSameVariable() {
        assertThat(transformed("json-control", "pick(booking, 'guest').guest", BOOKING)).isEqualTo("Ada");
        assertThat(transformed("json-control2", "formatDate(1765013400000, 'yyyy-MM-dd')")).isEqualTo("2025-12-06");
    }

    @Test
    void jsonParseReadsAVariableThatHoldsJson() {
        assertThat(transformed("json-jsonparse", "jsonParse(booking).guest", BOOKING)).isEqualTo("Ada");
    }

    @Test
    void jsonNamespaceParseReadsAVariableThatHoldsJson() {
        assertThat(transformed("json-jsoncolon", "json:parse(booking).guest", BOOKING)).isEqualTo("Ada");
    }

    @Test
    void jsonParseWorksInAStepInput() {
        Definitions.deploy(definitions, """
                id: json-input
                name: input
                version: 1
                steps:
                  - { id: start, type: START, name: Start }
                  - { id: x, type: ACTION, topic: t, name: X, preconditionStepId: start, input: { guest: "${jsonParse(booking).guest}" } }
                  - { id: end, type: END, name: End, preconditionStepId: x }
                """);
        createProcess("json-input", "json-input", BOOKING);
        assertThat(process("json-input").getStatus()).as(errorsOf("json-input").toString()).isEqualTo(ProcessStatus.COMPLETED);
    }

    @Test
    void formatDateReadsEpochMillisecondsFromAVariable() {
        assertThat(transformed("json-epoch", "formatDate(placedAt, 'yyyy-MM-dd')", new Variable("placedAt", "1765013400000")))
                .isEqualTo("2025-12-06");
    }

    @Test
    void addDurationReadsEpochMillisecondsFromAVariable() {
        assertThat(transformed("json-epoch-add", "addDuration(placedAt, 'P1D')", new Variable("placedAt", "1765013400000")))
                .isEqualTo("2025-12-07T09:30:00Z");
    }
}
